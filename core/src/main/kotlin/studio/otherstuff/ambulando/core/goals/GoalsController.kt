package studio.otherstuff.ambulando.core.goals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import studio.otherstuff.ambulando.core.transport.*

/**
 * Screen state for the personal Goals list and the goal being viewed. One controller serves one workspace boundary;
 * every network step re-checks [current] so a locked, switched or access-removed workspace can neither load nor save.
 */
class GoalsController(
    private val api: TowerAPI,
    private val workspace: String,
    private val app: String,
    private val viewer: String,
    private val local: GoalsLocalContent? = null,
    private val allAccessible: Boolean = false,
    private val current: () -> Boolean,
) {
    constructor(api: TowerAPI, workspace: String, app: String, viewer: String, current: () -> Boolean) : this(api, workspace, app, viewer, null, false, current)

    /** A goal file that exists but cannot be shown (newer app version, damaged content). It is never rewritten. */
    data class Unreadable(val fileId: String, val name: String, val reason: String)

    data class State(
        val loading: Boolean = false,
        val loaded: Boolean = false,
        val goals: List<GoalDocument> = emptyList(),
        /** Where goals live, or why they cannot be used yet. Null until the first load finishes. */
        val space: GoalsSpaceState? = null,
        val unreadable: List<Unreadable> = emptyList(),
        /** Plain-language reason the last load failed; the previous goals stay visible. */
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val gate = Mutex()
    private val refreshing = Mutex()
    @Volatile private var ownerOnly = false
    @Volatile private var observedHeads: Map<String,FileRecord>? = null

    fun goal(fileId: String): GoalDocument? = _state.value.goals.firstOrNull { it.id == fileId }

    /** Local hydration never queues behind an in-flight online refresh. */
    suspend fun hydrate() {
        if (local != null && current()) {
            val expected=_state.value
            val saved=withContext(Dispatchers.IO) { local.load() }
            val content = saved ?: withContext(Dispatchers.IO) { local.visible(expected) }
            val heads=observedHeads
            val cached=if(heads==null)content else content.copy(goals=content.goals.filter { doc -> heads[doc.id]?.let { doc.matchesHead(it) }==true })
            if (current() && _state.compareAndSet(expected,cached.copy(loading=expected.loading))) {
                (saved?.space as? GoalsSpaceState.Ready)?.let { ownerOnly=it.ownerOnly }
            }
        }
    }
    suspend fun refresh() {
        hydrate()
        // Entry, resume and store notifications can overlap. They share the current refresh,
        // rather than serialising another whole-workspace fetch behind it.
        if (!refreshing.tryLock()) return
        try { refreshOnline() } finally { observedHeads=null; refreshing.unlock() }
    }
    private suspend fun refreshOnline() = gate.withLock {
        _state.update { it.copy(loading = true) }
        var localToken=local?.token()
        try {
            check(current()) { "Unlock an accessible workspace to open goals." }
            val space = api.goalsSpace(workspace, app, viewer, ownerOnly)
            check(current())
            _state.update { it.copy(space=space) }
            val channels = linkedSetOf<String>()
            (space as? GoalsSpaceState.Ready)?.let { channels += it.channel.id }
            if (allAccessible) {
                for (scope in api.scopes(workspace, app).onEach { require(it.workspaceId == workspace) }.filterNot { it.accessRemoved }) {
                    check(current())
                    channels += api.channels(workspace, scope.id, app).onEach { require(it.workspaceId == workspace && it.scopeId == scope.id) }.filterNot { it.accessRemoved }.map { it.id }
                }
            }
            val files = channels.flatMap { channel ->
                check(current())
                try { api.goalFiles(workspace, app, channel) }
                catch (e: TowerError.Http) {
                    if (e.status !in setOf(403,404)) throw e
                    val revoked=_state.value.goals.filter { it.file.channelId==channel }
                    revoked.forEach { local?.remove(it.id) }
                    _state.update { it.copy(goals=it.goals.filterNot { doc -> doc.file.channelId==channel }) }
                    emptyList()
                }
            }.distinctBy { it.id }
            // The complete file list establishes removals before any slow content read. Only verified
            // documents are added below; an old revision is never reused in place of a fresh read.
            observedHeads=files.associateBy { it.id }
            if (local!=null) {
                val (matched,token)=withContext(Dispatchers.IO) { local.discardObsolete(files,localToken) }
                if (!matched) { observedHeads=null; hydrate(); _state.update { it.copy(loading=false) }; return@withLock }
                localToken=token
            }
            check(current())
            _state.update { it.copy(space = space, goals = it.goals.filter { doc -> observedHeads?.get(doc.id)?.let { head -> doc.matchesHead(head) }==true }) }
            val goals = ArrayList<GoalDocument>(); val unreadable = ArrayList<Unreadable>()
            val publication = Mutex()
            coroutineScope {
                val pending = Channel<FileRecord>(2)
                repeat(2) {
                    launch {
                        for (file in pending) {
                            check(current())
                            try {
                                val doc = api.readGoal(workspace, app, file)
                                publication.withLock {
                                    check(current()); goals += doc
                                    if (local == null || local.token() == localToken) {
                                        val state = _state.value
                                        val next = state.copy(loaded = true, goals = (state.goals.filterNot { it.id == file.id } + doc).sortedWith(order))
                                        val filtered=visible(next)
                                        check(current())
                                        _state.value = filtered
                                    }
                                }
                            } catch (e: TowerError.Http) {
                                if (e.status !in setOf(403,404)) throw e
                                local?.remove(file.id)
                                _state.update { it.copy(goals=it.goals.filterNot { doc -> doc.id==file.id }) }
                            } catch (e: GoalError) {
                                publication.withLock {
                                    val bad = Unreadable(file.id,file.displayName,e.message ?: "Could not be read.")
                                    unreadable += bad
                                    _state.update { it.copy(goals=it.goals.filterNot { doc -> doc.id==file.id }, unreadable=unreadable.toList()) }
                                }
                            }
                        }
                    }
                }
                for (file in files) pending.send(file)
                pending.close()
            }
            check(current())
            if(local!=null && local.token()!=localToken) {
                observedHeads=null; hydrate(); _state.update { it.copy(loading=false) }; return@withLock
            }
            val next = State(loaded = true, goals = goals.sortedWith(order), space = space, unreadable = unreadable)
            val filtered=visible(next)
            check(current())
            _state.value = filtered
            local?.save(_state.value)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (!current()) _state.value = State(error = userMessage(e))
            else if(e is TowerError.Http && e.status in setOf(403, 404)) {
                local?.clear(); _state.value = State(error = userMessage(e))
            } else _state.update { it.copy(loading = false, error = userMessage(e)) }
        }
    }

    private suspend fun visible(state: State): State = if (local == null) state else withContext(Dispatchers.IO) { local.visible(state) }

    /** Creates the private Goals channel (null [scopeId]: the disclosed owner-only fallback) and loads it. */
    suspend fun setUp(scopeId: String?, agentActorIds: List<String>) {
        gate.withLock {
            check(current()) { "Unlock an accessible workspace to set up goals." }
            check(_state.value.space is GoalsSpaceState.NeedsSetup) { "Goals are already set up." }
            api.createGoalsSpace(workspace, app, viewer, scopeId, agentActorIds)
            if (scopeId == null) ownerOnly = true
        }
        refresh()
    }

    /** Lets one agent contribute to the owner's goals, or stops it. Only the owner of the channel can change this. */
    suspend fun setAgentAccess(agent: studio.otherstuff.ambulando.core.transport.MemberRecord, enabled: Boolean) {
        gate.withLock {
            check(current()) { "Unlock an accessible workspace to change access." }
            val ready = _state.value.space as? GoalsSpaceState.Ready ?: error("Set up goals first.")
            check(!ready.ownerOnly) { "Agents cannot use the owner-only space." }
            api.setGoalsAgentAccess(workspace, app, ready.channel.id, agent, enabled)
        }
        refresh()
    }

    /** Save completion and details together, including revision guards for dependent goals. */
    suspend fun saveDetails(base: GoalDocument, details: GoalEdit.Details, status: GoalStatus) {
        require(details.base == base.goal && status != GoalStatus.ARCHIVED && base.goal.status != GoalStatus.ARCHIVED)
        if (status == base.goal.status) {
            edit(base.id, details)
        } else if (base.file.raw.string("goals_authority") == "relational") {
            val node = base.goal.tree ?: throw GoalError.Unsupported
            val phase = if (status == GoalStatus.COMPLETED) GoalPhase.DONE else GoalPhase.WAIT
            gate.withLock {
                updateTree(base, node.copy(phase = phase, blocker = ""), null, false, status,
                    mutation = PlanMutation.Details(details))
            }
        } else {
            edit(base.id, details, GoalEdit.SetStatus(base.goal.status, status))
        }
    }

    suspend fun changeTree(doc: GoalDocument, next: GoalTree, newGoal: Goal? = null, predecessor: Boolean = false) = gate.withLock {
        updateTree(doc, next, newGoal, predecessor, null)
    }

    suspend fun addRelation(link: GoalRelation) = gate.withLock {
        val node = link.target.goal.tree ?: throw GoalError.Unsupported
        val ids = link.inputs(node)
        if (link.source.id in ids) throw GoalError.Invalid("This link already exists.")
        val next = if (link.parent) node.copy(parents = ids + link.source.id) else node.copy(before = ids + link.source.id)
        updateTree(link.target, next, null, false, null, mutation = PlanMutation.Add(link.source))
    }

    suspend fun replaceRelation(link: GoalRelation, next: GoalRelation?) = gate.withLock {
        val doc = link.target
        updateTree(doc, doc.goal.tree ?: throw GoalError.Unsupported, null, false, null,
            mutation = PlanMutation.Replace(link, next))
    }

    suspend fun delete(doc: GoalDocument) = gate.withLock {
        updateTree(doc, doc.goal.tree ?: throw GoalError.Unsupported, null, false, null, mutation = PlanMutation.Delete)
    }

    suspend fun promoteCheckpoint(doc: GoalDocument, checkpoint: String, existing: GoalDocument? = null) = gate.withLock {
        updateTree(doc, doc.goal.tree ?: throw GoalError.Unsupported, null, false, null, checkpoint, existing)
    }

    private suspend fun updateTree(doc: GoalDocument, next: GoalTree, newGoal: Goal?, predecessor: Boolean,
                                   status: GoalStatus?, checkpoint: String? = null, existing: GoalDocument? = null, mutation: PlanMutation? = null) {
        check(current())
        val channel = (_state.value.space as? GoalsSpaceState.Ready)?.channel?.id
            ?: throw GoalError.Invalid("Set up goals first.")
        val repository = api.goalsRelational ?: throw GoalError.Invalid("Native Goals storage is required.")
        val saved = withContext(Dispatchers.IO) { repository.changeTree(channel, doc, next, newGoal, predecessor, status, checkpoint, existing, mutation) }
        check(current())
        observedHeads = observedHeads?.filterValues { it.channelId != channel }?.plus(saved.associate { it.id to it.file })
        fun merged(state: State) = state.copy(goals = (state.goals.filter { it.file.channelId != channel } + saved).sortedWith(order))
        // Persist before removing the composable that owns the save coroutine and its navigation callback.
        GoalGraph.from(saved).validate()
        local?.save(merged(_state.value))
        check(current())
        _state.update(::merged)
    }

    suspend fun create(goal: Goal): GoalDocument = gate.withLock {
        check(current()) { "Unlock an accessible workspace to save goals." }
        val ready = _state.value.space as? GoalsSpaceState.Ready ?: throw GoalError.Invalid("Set up goals before adding one.")
        val created = api.createGoal(workspace, app, ready.channel.id, goal)
        publish(created); created
    }

    /** Throws [GoalError.Conflict] / [GoalSaveFailed] with a readable message; the saved goal is unchanged in both cases. */
    suspend fun edit(fileId: String, vararg edits: GoalEdit): GoalDocument = gate.withLock {
        check(current()) { "Unlock an accessible workspace to save goals." }
        val doc = goal(fileId)
        val status = edits.singleOrNull() as? GoalEdit.SetStatus
        if (doc != null && status != null && doc.file.raw.string("goals_authority") == "relational") {
            status.apply(doc.goal)
            val node = doc.goal.tree ?: throw GoalError.Unsupported
            val phase = if (status.value == GoalStatus.COMPLETED) GoalPhase.DONE else GoalPhase.WAIT
            updateTree(doc, node.copy(phase = phase), null, false, status.value)
            return@withLock goal(fileId) ?: throw GoalError.Invalid("Goal unavailable.")
        }
        val saved = api.editGoal(workspace, app, fileId, edits.toList())
        check(current())
        publish(saved); saved
    }

    /**
     * Moves goal [fileId] to [toIndex] among [items] (one status group, in focus order) by saving [GoalFocus.planMove]'s
     * writes one at a time, top first. Each write is that goal's own expectation-checked edit against its current version.
     * The first refusal (reordered elsewhere, removed, denied) stops the move: later writes are not attempted and the plan
     * is never retried as a whole; the goals are reloaded and [GoalMoveIncomplete] says how many changes were saved.
     * Every partial result is still a valid order. Returns the number of writes saved.
     */
    suspend fun move(items: List<GoalDocument>, fileId: String, toIndex: Int): Int {
        val plan = GoalFocus.planMove(items, fileId, toIndex)
        plan.forEachIndexed { saved, write ->
            try { edit(write.fileId, write.edit) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                runCatching { refresh() }
                throw GoalMoveIncomplete(saved, plan.size, (if (e is GoalError || e is GoalSaveFailed) e.message else null) ?: userMessage(e))
            }
        }
        return plan.size
    }

    /** Re-reads one goal from Tower (e.g. after a conflict or an agent edit). */
    suspend fun reload(fileId: String): GoalDocument = gate.withLock {
        check(current())
        val ready=(_state.value.space as? GoalsSpaceState.Ready) ?: (api.goalsSpace(workspace,app,viewer,ownerOnly) as? GoalsSpaceState.Ready)
            ?: throw GoalError.Invalid("This goal is not in your Goals space.")
        api.readGoal(workspace, app, fileId).also {
            if(it.file.channelId!=ready.channel.id)throw GoalError.Invalid("This goal is not in your Goals space.")
            publish(it)
        }
    }

    private suspend fun publish(doc: GoalDocument) {
        check(current())
        if (local?.wasDeleted(doc.id) == true) throw GoalError.Invalid("This goal was deleted.")
        observedHeads=observedHeads?.plus(doc.id to doc.file)
        _state.update { s -> s.copy(goals = (s.goals.filterNot { it.id == doc.id } + doc).sortedWith(order), loading = false, loaded = true, error = null) }
        local?.save(_state.value)
    }

    /** The shared focus order (status, chosen rank, then date and name), the same on every client. */
    private val order = GoalFocus.comparator

    private fun userMessage(e: Exception): String = when (e) {
        is GoalError -> e.message ?: "The goal could not be read."
        else -> ConnectionFailure.userMessage(e) ?: "Goals could not be loaded."
    }
}

/** A focus move stopped after [saved] of [total] rank changes; the order shown after reloading is valid. */
class GoalMoveIncomplete(val saved: Int, val total: Int, val reason: String) :
    Exception("Saved $saved of $total order change${if (total == 1) "" else "s"}. $reason")
