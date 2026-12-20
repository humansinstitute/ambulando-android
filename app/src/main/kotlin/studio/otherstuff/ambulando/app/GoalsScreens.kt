package studio.otherstuff.ambulando.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.Button
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.work.EmptyNote
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.artefactFile
import studio.otherstuff.ambulando.core.transport.doc
import studio.otherstuff.ambulando.core.transport.string
import java.util.UUID

/** Personal goals: a list of goals, each a named aim with a checkpoint timeline and links to existing work. */
@Composable internal fun GoalsScreen(model: AppModel) {
    val w = model.workspace ?: return
    val goals = rememberGoals(model, allAccessible = true) ?: return
    val services = LocalAppServices.current
    val state by goals.state.collectAsState()
    var creating by remember(goals) { mutableStateOf(false) }
    var access by remember(goals) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    GoalsRefresh(model, goals)
    val ready = state.space as? GoalsSpaceState.Ready
    GoalsOverview(state, controller = goals, focusKey = "${model.activeBoundaryId}|${w.appNpub}|${w.id}", canAdd = ready != null && services.unlocked && !w.accessRemoved, onAdd = { creating = true }, onSettings = { access = true },
        onRetry = { scope.launch { goals.refresh() } }, onOpen = { services.open(WorkRoute.Goal(w.id, it)) }, setup = { GoalsSetupCard(goals, it) })
    ready?.let { if (access) AgentAccessDialog(goals, it) { access = false } }
    if (creating) GoalEditorDialog(null, onDismiss = { creating = false }) { name, description, start, target, _ ->
        val created = goals.create(plannedGoal(name, description, start, target))
        creating = false
        services.open(WorkRoute.Goal(w.id, created.id))
    }
}

/** The Goals page itself, free of controllers so it can be exercised with any state: header, Add goal, settings, then every goal as a card. */
@Composable internal fun GoalsOverview(
    state: GoalsController.State, canAdd: Boolean, onAdd: () -> Unit, onSettings: () -> Unit, onRetry: () -> Unit, onOpen: (String) -> Unit,
    setup: @Composable (GoalsSpaceState.NeedsSetup) -> Unit, controller: GoalsController? = null, focusKey: String? = null,
) {
    var showClosed by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable(controller) { mutableStateOf(PlanFilter.ALL) }
    val ready = state.space as? GoalsSpaceState.Ready
    Column(Modifier.fillMaxSize().background(Amb.colors.canvas)) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("WORKSPACE", fontSize = AmbType.caption2, letterSpacing = 1.5.sp, color = Amb.colors.mutedForeground)
                Text("Goals", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, color = Amb.colors.foreground, modifier = Modifier.semantics { heading() }.testTag("goals.title"))
            }
            if (ready != null && !ready.ownerOnly) IconButton(onClick = onSettings, modifier = Modifier.testTag("goals.agents")) {
                Icon(Icons.Outlined.Settings, "Goal settings: agent access", tint = Amb.colors.mutedForeground)
            }
            Button(onClick = onAdd, enabled = canAdd, modifier = Modifier.testTag("goals.new")) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add goal")
            }
        }
        state.error?.let { message ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, color = Amb.colors.destructive, fontSize = AmbType.footnote, modifier = Modifier.weight(1f).testTag("goals.error"))
                TextButton(onClick = onRetry) { Text("Retry") }
            }
        }
        if ((!state.loaded || state.loading && state.goals.isEmpty()) && state.error == null) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("goals.loading"))
        val context = androidx.compose.ui.platform.LocalContext.current
        val preferences = remember { context.getSharedPreferences("goal-focus", 0) }
        var choice by rememberSaveable(controller, focusKey) {
            mutableStateOf(focusKey?.let { preferences.getString("view|$it", null) })
        }
        fun choose(label: String) {
            choice = label
            if (focusKey != null) preferences.edit().putString("view|$focusKey", label).apply()
        }
        var hide by rememberSaveable(controller) { mutableStateOf(false) }
        val views = key(controller, focusKey) { androidx.compose.runtime.saveable.rememberSaveableStateHolder() }
        var table by rememberSaveable(controller) { mutableStateOf(false) }
        val graph = remember(state.goals) { graphOf(state.goals) }
        val ranked = remember(graph) { rankedOutputs(state.goals, graph) }
        val outputs = remember(graph, hide) { if (hide) ranked.filterNot { it.finished() } else ranked }
        val initial = remember(graph) { initialOutcome(ranked, graph) }
        val mode = when {
            outputs.isEmpty() && (choice == null || choice == "Focus") -> "Goals"
            choice != null -> choice
            initial != null -> "Focus"
            else -> "Goals"
        }
        val matches = remember(graph, filter, hide) { filter.applyTo(state.goals, graph).filterNot { hide && it.finished() } }
        val active = matches.filter { filter != PlanFilter.ALL || it.goal.status == GoalStatus.ACTIVE }
        val closed = if (filter == PlanFilter.ALL) matches.filter { it.goal.status != GoalStatus.ACTIVE } else emptyList()
        if (state.goals.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            var menu by remember { mutableStateOf(false) }
            Box {
                FilterChip(filter != PlanFilter.ALL, { menu = true }, { Text("${filter.label} · ${matches.size}") },
                    trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, "Filter goals") })
                DropdownMenu(menu, { menu = false }) {
                    for (option in PlanFilter.entries) DropdownMenuItem(
                        text = { Text(option.label) }, onClick = {
                            filter = option
                            if (option == PlanFilter.DONE) hide = false
                            if (mode == "Focus" && option != PlanFilter.ALL) choice = "Goals"
                            menu = false })
                }
            }
            Spacer(Modifier.width(8.dp))
            FilterChip(hide, {
                hide = !hide
                if (hide && filter == PlanFilter.DONE) filter = PlanFilter.ALL
                if (!hide) showClosed = true
            }, { Text(if (hide) "Show completed" else "Hide completed") })
            if (filter != PlanFilter.ALL) TextButton({ filter = PlanFilter.ALL }) { Text("Clear") }
        }
        if (state.goals.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            if (outputs.isNotEmpty()) {
                FilterChip(mode == "Focus", { choose("Focus"); filter = PlanFilter.ALL }, { Text("Focus") })
                TextButton({ choose("Tree"); filter = PlanFilter.ALL }) { Text("Full board") }
            }
            for (label in listOf("Goals", "Split", "Tree")) {
                FilterChip(mode == label, { choose(label) }, { Text(label) })
                Spacer(Modifier.width(6.dp))
            }
            if (mode == "Goals" || mode == "Split") TextButton({ table = !table }) { Text(if (table) "Cards" else "Table") }
        }
        var adding by remember(controller, focusKey) { mutableStateOf<GoalDocument?>(null) }
        if (controller != null) adding?.let { StepDialog(it, controller) { adding = null } }
        if (mode == "Focus" && outputs.isNotEmpty()) {
            views.SaveableStateProvider("focus") {
                OutcomeView(outputs, state.goals, hide, focusKey, ready?.channel?.id?.takeIf { canAdd && controller != null }, { adding = it }, onOpen)
            }
            return@Column
        }
        if (mode in listOf("Split", "Tree") && state.goals.isNotEmpty()) {
            views.SaveableStateProvider("tree") {
                GoalBoard(state.goals, matches, graph, filter, controller,
                ready?.channel?.id?.takeIf { canAdd }, onOpen,
                Modifier.fillMaxWidth().fillMaxHeight(if (mode == "Tree") 1f else .48f), hide)
            }
            if (mode == "Tree") return@Column
        }
        // Cards fill the width: one column on a phone, more on a tablet or desktop window. Every accessible goal scrolls into view.
        LazyVerticalGrid(
            if (table) GridCells.Fixed(1) else GoalGridCells, Modifier.fillMaxSize().testTag("goals.list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val space = state.space) {
                is GoalsSpaceState.NeedsSetup -> item("setup", span = { GridItemSpan(maxLineSpan) }) { setup(space) }
                is GoalsSpaceState.Unsafe -> item("unsafe", span = { GridItemSpan(maxLineSpan) }) { Text(space.reason, color = Amb.colors.destructive, modifier = Modifier.testTag("goals.unsafe")) }
                is GoalsSpaceState.Ready -> if (space.ownerOnly) item("owneronly", span = { GridItemSpan(maxLineSpan) }) {
                    Text("Your personal goal creation channel is owner-only. Agents cannot be given access to that channel; other accessible workspace goals can still appear below.", fontSize = AmbType.caption, color = Amb.colors.mutedForeground, modifier = Modifier.testTag("goals.ownerOnly"))
                }
                null -> {}
            }
            if (state.loaded && !state.loading && state.goals.isEmpty() && state.unreadable.isEmpty()) item("empty", span = { GridItemSpan(maxLineSpan) }) {
                EmptyNote("No goals yet", Icons.Outlined.Flag, "A goal is something you are working toward, with checkpoints along the way and the chats, tasks and documents that help. This view combines goals you can access across this workspace.")
            }
            if (filter != PlanFilter.ALL && matches.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Text("No matching goals")
            }
            items(active, key = { it.id }) { PlanRow(it, graph, table, onOpen, controller, canAdd && ready?.channel?.id == it.file.channelId) }
            if (closed.isNotEmpty()) {
                item("closed", span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(onClick = { showClosed = !showClosed }, modifier = Modifier.testTag("goals.closed")) {
                        Text((if (showClosed) "Hide " else "Show ") + "completed and archived (${closed.size})")
                    }
                }
                if (showClosed) items(closed, key = { "c" + it.id }) { PlanRow(it, graph, table, onOpen, controller, canAdd && ready?.channel?.id == it.file.channelId) }
            }
            items(state.unreadable, key = { "u" + it.fileId }) { bad ->
                Column(Modifier.fillMaxWidth().border(BorderStroke(1.dp, Amb.colors.border), RoundedCornerShape(Amb.radiusPanel)).padding(14.dp).testTag("goals.unreadable")) {
                    Text(bad.name, fontWeight = FontWeight.Medium, color = Amb.colors.foreground)
                    Text(bad.reason, fontSize = AmbType.caption, color = Amb.colors.mutedForeground)
                }
            }
        }
    }
}

/** One column on a phone, more as the window widens. */
internal val GoalGridCells = GridCells.Adaptive(minSize = 340.dp)

/** A goal in Home's card language, given room: name and checkpoint dots, a readable description, a progress bar, count and dates. */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PlanRow(doc: GoalDocument, graph: GoalGraph, table: Boolean, open: (String) -> Unit, controller: GoalsController?, writable: Boolean) {
    Row {
        Box(Modifier.weight(1f)) { PlanContent(doc, graph, table, open) }
        if (controller != null) GoalActions(doc, controller, writable)
    }
}

@Composable private fun PlanContent(doc: GoalDocument, graph: GoalGraph, table: Boolean, open: (String) -> Unit) {
    if (table) Row(Modifier.fillMaxWidth().clickable { open(doc.id) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(doc.goal.name, Modifier.weight(1f))
        Text(doc.goal.targetDate ?: "—", fontSize = 12.sp)
        PlanLabel(doc, graph)
    } else GoalCard(doc, graph) { open(doc.id) }
}

@Composable internal fun GoalCard(doc: GoalDocument, graph: GoalGraph? = null, onOpen: () -> Unit) {
    val amb = Amb.colors
    val goal = doc.goal
    val shape = RoundedCornerShape(Amb.radiusPanel)
    val total = goal.activeCheckpoints.size
    Column(
        Modifier.fillMaxWidth().clip(shape).background(amb.card, shape).border(BorderStroke(1.dp, amb.border), shape)
            .clickable(onClickLabel = "Open goal", onClick = onOpen).padding(18.dp)
            .semantics(mergeDescendants = true) { stateDescription = GoalFormat.progress(goal) }.testTag("goals.card"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Text(goal.name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = amb.foreground, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).testTag("goals.card.name"))
            if (goal.status != GoalStatus.ACTIVE) { Spacer(Modifier.width(8.dp)); StatusPill(goal.status) }
        }
        if (graph != null && goal.status == GoalStatus.ACTIVE) PlanLabel(doc, graph)
        if (goal.displayDescription.isNotBlank()) Text(goal.displayDescription, fontSize = AmbType.subheadline, color = amb.mutedForeground, maxLines = 4, overflow = TextOverflow.Ellipsis)
        if (total > 0) {
            CheckpointDots(goal)
            LinearProgressIndicator(progress = { goal.reachedCount.toFloat() / total }, modifier = Modifier.fillMaxWidth().clearAndSetSemantics {}, color = amb.primaryButton, trackColor = amb.border)
        }
        Text(GoalFormat.progress(goal), fontSize = AmbType.caption, color = amb.mutedForeground, modifier = Modifier.testTag("goals.card.progress"))
        val start = GoalFormat.date(goal.startDate); val target = GoalFormat.date(goal.targetDate)
        if (start != null || target != null) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            start?.let { Text("Start $it", fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1) }
            target?.let { Text("Target $it", fontSize = AmbType.caption, color = amb.mutedForeground, maxLines = 1) }
        }
    }
}

@Composable private fun StatusPill(status: GoalStatus) {
    Text(
        if (status == GoalStatus.COMPLETED) "Completed" else "Archived", fontSize = AmbType.caption2, color = Amb.colors.monogramForeground,
        modifier = Modifier.background(Amb.colors.monogram, RoundedCornerShape(20.dp)).padding(horizontal = 8.dp, vertical = 2.dp).testTag("goal.status"),
    )
}

/** Reloads on entry, when the app returns to the foreground and when this workspace's files change (another device or an agent saved). */
@Composable internal fun GoalsRefresh(model: AppModel, goals: GoalsController) {
    val w = model.workspace ?: return
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val runtime = model.active ?: return
    LaunchedEffect(goals, runtime) { goals.followReadiness(runtime.activity) }
    LaunchedEffect(lifecycle, goals, runtime) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) { delay(30_000); if(runtime.activity.isOpen) goals.refresh() }
        }
    }
    DisposableEffect(lifecycle, goals) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) model.act { goals.refresh() } }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(goals, w.id) {
        model.store.changes.stream().collect { changes ->
            if (changes.any { (it.workspaceId == null || it.workspaceId == w.id) && it.table in setOf(StoreTable.FILES,StoreTable.CHANNELS,StoreTable.ACCESS,StoreTable.WORKSPACES) }) { goals.hydrate(); delay(1500); goals.refresh() }
        }
    }
}

/**
 * A File opened by reference (a mention, search, a chip) that is one of the viewer's goals shows the goal, not its JSON.
 * Anything else, or a goal file this viewer's Goals space does not hold, keeps the ordinary [file] view.
 */
@Composable internal fun GoalOrFile(model: AppModel, fileId: String, file: @Composable () -> Unit) {
    val w = model.workspace ?: return file()
    val stored by remember(w.id, fileId) { model.store.liveQuery({ it.workspaceId == w.id && it.table in setOf(StoreTable.FILES,StoreTable.CHANNELS,StoreTable.ACCESS,StoreTable.WORKSPACES) }) { model.store.reader.file(w.id, fileId) } }.collectAsState(null)
    val record = stored
    if (record != null && (record.accessRemoved || !GoalFiles.isGoal(record))) return file()
    val goals = rememberGoals(model, allAccessible = true) ?: return file()
    val state by goals.state.collectAsState()
    var resolving by remember(goals,fileId) { mutableStateOf(true) }
    LaunchedEffect(goals,fileId) { try { goals.refresh() } finally { resolving=false } }
    // A changed revision removes the stale row before its replacement is read.
    // Keep the screen's refresh coroutine alive across that gap, without showing the old row.
    val present = state.goals.any { it.id == fileId }
    var opened by remember(goals, fileId) { mutableStateOf(false) }
    if (present && !opened) SideEffect { opened = true }
    when {
        present || (opened && state.loading) -> GoalScreen(model, fileId)
        resolving -> LinearProgressIndicator(Modifier.fillMaxWidth().testTag("goal.file.loading"))
        record != null && (state.space as? GoalsSpaceState.Ready)?.channel?.id == record.channelId ->
            Text(state.error ?: "This goal is unavailable.",modifier=Modifier.testTag("goal.file.unavailable"))
        else -> file()
    }
}

/** One goal, laid out as the approved example: aim, dates, timeline, then associated work. */
@Composable internal fun GoalScreen(model: AppModel, fileId: String) {
    val w = model.workspace ?: return
    val c = model.connection ?: return
    val goals = rememberGoals(model, allAccessible = true) ?: return
    val services = LocalAppServices.current
    val state by goals.state.collectAsState()
    val doc = state.goals.firstOrNull { it.id == fileId }
    val scope = rememberCoroutineScope()
    var message by remember(fileId) { mutableStateOf<String?>(null) }
    var checkpoint by remember(fileId) { mutableStateOf<GoalCheckpoint?>(null) }
    var addingCheckpoint by remember(fileId) { mutableStateOf(false) }
    var linking by remember(fileId) { mutableStateOf(false) }
    var pinning by remember(fileId) { mutableStateOf(false) }
    var choosingChannel by remember(fileId) { mutableStateOf(false) }
    var channelBase by remember(fileId) { mutableStateOf<String?>(null) }
    var statusMenu by remember(fileId) { mutableStateOf(false) }
    var confirm by remember(fileId) { mutableStateOf<GoalStatus?>(null) }
    GoalsRefresh(model, goals)
    val links by produceState(emptyList<ResolvedGoalLink>(), doc?.goal?.links, w.id) {
        val current = doc?.goal?.links ?: return@produceState
        model.store.liveQuery({ it.workspaceId == w.id }) { model.store.reader.associatedGoalLinks(w.id, fileId, current) }.collect { value = it }
    }
    val pinned by produceState(emptyList<ResolvedGoalLink>(), doc?.goal?.pinnedRefs, w.id) {
        val current = doc?.goal?.pinnedRefs ?: return@produceState
        model.store.liveQuery({ it.workspaceId == w.id }) { model.store.reader.resolveGoalLinks(w.id, current) }.collect { value = it }
    }
    /** Runs one change; a conflict reloads the saved goal and says so, nothing is lost silently. */
    fun change(vararg edits: GoalEdit) {
        scope.launch {
            message = try { goals.edit(fileId, *edits); null }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: GoalError.Conflict) { runCatching { goals.reload(fileId) }; e.message + " The latest version is shown; nothing was overwritten." }
            catch (e: GoalError) { e.message }
            catch (e: GoalSaveFailed) { e.message }
            catch (e: Exception) { studio.otherstuff.ambulando.core.transport.ConnectionFailure.userMessage(e) ?: "Could not save." }
        }
    }
    if (doc == null) {
        Column(Modifier.fillMaxSize().padding(24.dp)) {
            if (!state.loaded || state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Text("This goal is not available.", color = Amb.colors.mutedForeground, modifier = Modifier.testTag("goal.missing"))
        }
        return
    }
    val goal = doc.goal
    val active = goal.activeCheckpoints
    var promoting by remember(doc.id) { mutableStateOf<Pair<GoalDocument, GoalCheckpoint>?>(null) }
    val readOnly = goal.status == GoalStatus.ARCHIVED || !services.unlocked || w.accessRemoved
    LazyColumn(Modifier.fillMaxSize().background(Amb.colors.canvas).testTag("goal.detail"), contentPadding = PaddingValues(horizontal = 22.dp, vertical = 18.dp)) {
        item("crumb") { Text("Home  /  Goals  /  ${goal.name}", fontSize = AmbType.caption, color = Amb.colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        item("plan") {
            GoalPlanEditor(goals, doc, state, readOnly)
        }
        item("head") {
            Row(Modifier.fillMaxWidth().padding(top = 18.dp), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(if (goal.status == GoalStatus.ACTIVE) "GOAL" else "GOAL · ${goal.status.wire.uppercase()}", fontSize = AmbType.caption2, color = Amb.colors.mutedForeground)
                    Text(goal.name, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, color = Amb.colors.foreground, modifier = Modifier.padding(top = 4.dp).testTag("goal.name"))
                }
                val exit = studio.otherstuff.ambulando.app.ui.shell.LocalRouteExit.current
                GoalActions(doc, goals, !readOnly && (state.space as? GoalsSpaceState.Ready)?.channel?.id == doc.file.channelId, showEdit = true) {
                    exit?.invoke() ?: services.open(WorkRoute.Goals(w.id))
                }
            }
            Row(Modifier.padding(top = 12.dp)) { GoalDiscussButton(model, doc, readOnly) }
            Text(goal.displayDescription, fontSize = 17.sp, color = Amb.colors.mutedForeground, modifier = Modifier.padding(top = 12.dp).testTag("goal.description"))
            Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                GoalFormat.date(goal.startDate)?.let { DateLabel("Started", it, "goal.start") }
                GoalFormat.date(goal.targetDate)?.let { DateLabel("Target", it, "goal.target") }
            }
            message?.let { Text(it, color = Amb.colors.destructive, fontSize = AmbType.footnote, modifier = Modifier.padding(top = 10.dp).testTag("goal.message")) }
        }
        item("discussion-channel") {
            val selected = goalDiscussionChannels(model).firstOrNull { it.id == goal.defaultChannelId }
            Row(Modifier.fillMaxWidth().padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Discussion channel", fontSize = AmbType.caption, color = Amb.colors.mutedForeground)
                    Text(when {
                        goal.defaultChannelId == null -> "Ask each time"
                        selected == null -> "Saved channel unavailable"
                        else -> listOfNotNull(model.scopes.firstOrNull { it.id == selected.scopeId }?.name, selected.name).joinToString(" · ")
                    }, color = if (goal.defaultChannelId != null && selected == null) Amb.colors.destructive else Amb.colors.foreground, modifier = Modifier.testTag("goal.defaultChannel"))
                }
                TextButton(onClick = { channelBase = goal.defaultChannelId; choosingChannel = true }, enabled = !readOnly, modifier = Modifier.testTag("goal.chooseChannel")) { Text("Change") }
            }
        }
        item("timeline-head") {
            HorizontalDivider(Modifier.padding(top = 24.dp), color = Amb.colors.border)
            Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Timeline", fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = Amb.colors.foreground, modifier = Modifier.weight(1f))
                Text(GoalFormat.progress(goal), fontSize = AmbType.caption, color = Amb.colors.mutedForeground, modifier = Modifier.testTag("goal.progress"))
            }
        }
        goal.checkpointTargets.forEach { (id, target) ->
            item("promotion-$id") {
                val linked = state.goals.find { it.id == target && it.file.channelId == doc.file.channelId }
                TextButton({ services.open(WorkRoute.Goal(w.id, target)) }, enabled = linked != null) {
                    Text(linked?.let { "Promoted goal · " + it.goal.name } ?: "Promoted goal unavailable")
                }
            }
        }
        active.forEachIndexed { index, cp ->
            item("cp-${cp.id}") {
                CheckpointRow(cp, next = cp.id == goal.nextCheckpointId, last = index == active.lastIndex, first = index == 0, readOnly = readOnly,
                    onPromote = if (doc.file.raw.string("goals_authority") == "relational" && goal.tree != null &&
                        (state.space as? GoalsSpaceState.Ready)?.channel?.id == doc.file.channelId)
                        ({ promoting = doc to cp }) else null,
                    onToggle = { change(GoalEdit.SetReached(cp.id, cp.reached, !cp.reached)) }, onEdit = { checkpoint = cp },
                    onUp = { change(GoalEdit.MoveCheckpoint(cp.id, index - 1)) }, onDown = { change(GoalEdit.MoveCheckpoint(cp.id, index + 1)) },
                    onRemove = { change(GoalEdit.RemoveCheckpoint(cp.id)) })
            }
        }
        item("add-checkpoint") {
            TextButton(onClick = { addingCheckpoint = true }, enabled = !readOnly && goal.checkpoints.size < Goal.MAX_CHECKPOINTS, modifier = Modifier.testTag("goal.addCheckpoint")) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add checkpoint")
            }
        }
        item("pins-head") {
            HorizontalDivider(Modifier.padding(top = 14.dp), color = Amb.colors.border)
            Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Pinned references", fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = Amb.colors.foreground, modifier = Modifier.weight(1f))
                TextButton(onClick = { pinning = true }, enabled = !readOnly, modifier = Modifier.testTag("goal.pin")) { Text("Pin reference") }
            }
        }
        item("pins") {
            Column(Modifier.fillMaxWidth().testTag("goal.pins")) {
                if (pinned.isEmpty()) Text("Pin a vision document, whiteboard or other key reference.", fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
                pinned.forEach { ref ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable(enabled = ref.available) { openLink(services, w.id, ref) }.padding(vertical = 10.dp).testTag("goal.pinnedReference")) {
                            Text(ref.title ?: "Not available to you", color = if (ref.available) Amb.colors.foreground else Amb.colors.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(ref.location, ref.detail).joinToString(" · ").ifBlank { "Removed, restricted or not synced yet" }, fontSize = AmbType.caption, color = Amb.colors.mutedForeground)
                        }
                        if (!readOnly) IconButton(onClick = { change(GoalEdit.Unpin(ref.link.type, ref.link.recordId)) }, modifier = Modifier.testTag("goal.unpin")) {
                            Icon(Icons.Outlined.Close, "Unpin ${ref.title ?: "this reference"}")
                        }
                    }
                }
            }
        }
        item("work-head") {
            HorizontalDivider(Modifier.padding(top = 14.dp), color = Amb.colors.border)
            Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Associated work", fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = Amb.colors.foreground, modifier = Modifier.weight(1f))
                TextButton(onClick = { linking = true }, enabled = !readOnly, modifier = Modifier.testTag("goal.link")) { Text("Link work") }
            }
        }
        item("work") {
            Text("Linked records and up to 500 recent outputs per type from discussions, as synced on this device.", fontSize = AmbType.caption, color = Amb.colors.mutedForeground)
            Column(Modifier.fillMaxWidth().background(Amb.colors.card, RoundedCornerShape(12.dp)).border(BorderStroke(1.dp, Amb.colors.border), RoundedCornerShape(12.dp))) {
                val groups = listOf(
                    Triple(GoalLinkType.CHAT, "Chats", Icons.Outlined.ChatBubbleOutline), Triple(GoalLinkType.TASK, "Tasks", Icons.Outlined.TaskAlt),
                    Triple(GoalLinkType.DOC, "Docs", Icons.Outlined.Description), Triple(GoalLinkType.FILE, "Files and artefacts", Icons.Outlined.Folder),
                )
                groups.forEach { (type, title, icon) ->
                    val rows = links.filter { it.link.type == type }
                    LinkGroup(type, title, icon, rows, readOnly,
                        onOpen = { r -> openLink(services, w.id, r) }, onUnlink = { r -> change(GoalEdit.Unlink(r.link.type, r.link.recordId)) })
                }
            }
        }
        item("lifecycle") {
            Row(Modifier.padding(top = 22.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (goal.status) {
                    GoalStatus.ACTIVE -> {
                        OutlinedButton(onClick = { confirm = GoalStatus.COMPLETED }, enabled = !readOnly && graphOf(state.goals.filter { it.file.channelId == doc.file.channelId }).canStart(doc.id), modifier = Modifier.testTag("goal.complete")) { Text("Mark complete") }
                        OutlinedButton(onClick = { confirm = GoalStatus.ARCHIVED }, enabled = !readOnly, modifier = Modifier.testTag("goal.archive")) { Text("Archive") }
                    }
                    GoalStatus.COMPLETED -> {
                        OutlinedButton(onClick = { change(GoalEdit.SetStatus(goal.status, GoalStatus.ACTIVE)) }, enabled = !readOnly, modifier = Modifier.testTag("goal.reopen")) { Text("Reopen") }
                        OutlinedButton(onClick = { confirm = GoalStatus.ARCHIVED }, enabled = !readOnly, modifier = Modifier.testTag("goal.archive")) { Text("Archive") }
                    }
                    GoalStatus.ARCHIVED -> OutlinedButton(onClick = { change(GoalEdit.SetStatus(goal.status, GoalStatus.ACTIVE)) }, enabled = services.unlocked && !w.accessRemoved, modifier = Modifier.testTag("goal.restore")) { Text("Restore") }
                }
            }
            Text("Progress is the checkpoints you reach. Linked tasks and chats stay where they are; removing a link or archiving never deletes them.",
                fontSize = AmbType.caption, color = Amb.colors.mutedForeground, modifier = Modifier.padding(top = 14.dp, bottom = 24.dp))
        }
    }
    if (addingCheckpoint) CheckpointDialog(null, onDismiss = { addingCheckpoint = false }) { title, date, description ->
        goals.edit(fileId, GoalEdit.AddCheckpoint(GoalCheckpoint(UUID.randomUUID().toString().replace("-", "").take(16), title.trim(), date, description?.trim()?.ifEmpty { null })))
        addingCheckpoint = false
    }
    promoting?.let { (source, cp) ->
        val options = remember(state.goals, source) {
            state.goals.filter { it.id != source.id && it.file.channelId == source.file.channelId &&
                it.goal.status != GoalStatus.ARCHIVED && it.goal.tree != null }
        }
        var existing by remember(source, cp) { mutableStateOf<GoalDocument?>(null) }
        var choosing by remember(source, cp) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { promoting = null },
            title = { Text("Promote “${cp.title}” to a goal?") },
            text = {
                Column {
                    Text("The goal becomes a child and predecessor of ${source.goal.name}. It replaces this checklist entry.")
                    Box {
                        TextButton({ choosing = true }) { Text(existing?.let { "Reuse · " + it.goal.name } ?: "Create new goal") }
                        if (choosing) GoalSearch(options, { choosing = false }, { existing = null; choosing = false }) {
                            existing = it
                            choosing = false
                        }
                    }
                    Text(if (existing == null) "Choose an existing goal above to reuse it across plans."
                        else "The shared goal keeps its details, progress and other links.")
                }
            },
            confirmButton = {
                TextButton({
                    val selected = existing
                    promoting = null
                    scope.launch {
                        try {
                            goals.promoteCheckpoint(source, cp.id, selected)
                            message = null
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) {
                            message = if (e is GoalError) e.message else "Promotion unconfirmed. Check the refreshed plan."
                            goals.refresh()
                        }
                    }
                }) { Text("Promote") }
            },
            dismissButton = { TextButton({ promoting = null }) { Text("Cancel") } })
    }
    checkpoint?.let { cp ->
        CheckpointDialog(cp, onDismiss = { checkpoint = null }) { title, date, description ->
            goals.edit(fileId, GoalEdit.UpdateCheckpoint(cp.id, cp, cp.copy(title = title, date = date, description = description)))
            checkpoint = null
        }
    }
    if (linking) GoalLinkPicker(model, goal, onDismiss = { linking = false }) { chosen ->
        goals.edit(fileId, GoalEdit.Link(chosen)); true
    }
    if (choosingChannel) GoalChannelPicker(model, channelBase, onDismiss = { choosingChannel = false }) { chosen ->
        goals.edit(fileId, GoalEdit.SetDefaultChannel(channelBase, chosen))
    }
    if (pinning) GoalLinkPicker(model, goal, onDismiss = { pinning = false }, pins = true) { chosen ->
        check(model.workspace?.id == w.id && model.connection?.id == c.id && services.unlocked && model.workspace?.accessRemoved == false) { "Open this goal again in its workspace to pin a reference." }
        // Cached candidates are discovery only: the original record must still pass its normal read ACL.
        val api = model.towerAPI(c)
        when (chosen.type) {
            GoalLinkType.DOC -> api.doc(w.id, w.appNpub, chosen.recordId).also { check(it.workspaceId == w.id && !it.archived && !it.accessRemoved) { "This document is unavailable." } }
            GoalLinkType.FILE -> api.artefactFile(w.id, w.appNpub, chosen.recordId).also { check(it.workspaceId == w.id && !it.archived && !it.accessRemoved) { "This file is unavailable." } }
            else -> error("Only Docs and Files can be pinned.")
        }
        check(model.workspace?.id == w.id && model.connection?.id == c.id && services.unlocked && model.workspace?.accessRemoved == false) { "The workspace changed. Open the goal again to continue." }
        goals.edit(fileId, GoalEdit.Pin(chosen)); true
    }
    confirm?.let { target ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (target == GoalStatus.COMPLETED) "Mark this goal complete?" else "Archive this goal?") },
            text = { Text(if (target == GoalStatus.COMPLETED) "The goal moves to Completed with its checkpoints and links intact. You can reopen it." else "The goal is hidden from your active list and made read-only. Its checkpoints and links are kept, linked work is not touched, and you can restore it.") },
            confirmButton = { TextButton(onClick = { confirm = null; change(GoalEdit.SetStatus(goal.status, target)) }, modifier = Modifier.testTag("goal.confirm")) { Text(if (target == GoalStatus.COMPLETED) "Mark complete" else "Archive") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

private fun openLink(services: studio.otherstuff.ambulando.app.ui.nav.AppServices, workspaceId: String, r: ResolvedGoalLink) {
    if (!r.available) return
    services.open(when (r.link.type) {
        GoalLinkType.TASK -> WorkRoute.Task(workspaceId, r.link.recordId)
        GoalLinkType.DOC -> WorkRoute.Doc(workspaceId, r.link.recordId)
        GoalLinkType.FILE -> WorkRoute.File(workspaceId, r.link.recordId)
        GoalLinkType.CHAT -> WorkRoute.Thread(workspaceId, r.channelId ?: r.link.channelId, r.link.recordId)
    })
}

@Composable private fun DateLabel(label: String, value: String, tag: String) {
    Row(Modifier.testTag(tag)) {
        Text("$label ", fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
        Text(value, fontSize = AmbType.footnote, color = Amb.colors.foreground)
    }
}

@Composable private fun CheckpointRow(
    cp: GoalCheckpoint, next: Boolean, last: Boolean, first: Boolean, readOnly: Boolean,
    onToggle: () -> Unit, onEdit: () -> Unit, onUp: () -> Unit, onDown: () -> Unit, onRemove: () -> Unit, onPromote: (() -> Unit)?,
) {
    val line = Amb.colors.border
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().testTag("goal.checkpoint").drawBehind {
        if (!last) drawLine(line, Offset(10.dp.toPx(), 28.dp.toPx()), Offset(10.dp.toPx(), size.height), 1.dp.toPx())
    }.padding(bottom = 22.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        val dotColor = if (cp.reached) Amb.colors.primary else Amb.colors.border
        Box(
            Modifier.padding(top = 3.dp).size(22.dp)
                .then(if (cp.reached) Modifier.background(Amb.colors.primaryButton, CircleShape) else Modifier.border(if (next) 6.dp else 1.5.dp, if (next) Amb.colors.primary else dotColor, CircleShape))
                .clickable(enabled = !readOnly, onClick = onToggle)
                .semantics { contentDescription = if (cp.reached) "Reached. Tap to mark not reached" else "Not reached. Tap to mark reached" }.testTag("goal.reach"),
            contentAlignment = Alignment.Center,
        ) { if (cp.reached) Text("✓", color = Amb.colors.primaryForeground, fontSize = 12.sp) }
        Column(Modifier.weight(1f)) {
            GoalFormat.short(cp.date)?.let { Text(it, fontSize = AmbType.caption, color = Amb.colors.mutedForeground) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(cp.title, fontSize = AmbType.body, fontWeight = FontWeight.Medium, color = Amb.colors.foreground, modifier = Modifier.testTag("goal.checkpoint.title"))
                if (next) Text("Next", fontSize = AmbType.caption2, color = Amb.colors.primaryText, modifier = Modifier.padding(start = 8.dp).background(Amb.colors.accent, RoundedCornerShape(20.dp)).padding(horizontal = 8.dp, vertical = 2.dp))
            }
            cp.description?.let { Text(it, fontSize = AmbType.footnote, color = Amb.colors.mutedForeground) }
        }
        if (!readOnly) Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(Amb.touchTarget).testTag("goal.checkpoint.menu")) { Icon(Icons.Outlined.MoreVert, "Checkpoint options") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; onEdit() }, modifier = Modifier.testTag("goal.checkpoint.edit"))
                if (onPromote != null) DropdownMenuItem(text = { Text("Promote to predecessor goal") },
                    onClick = { menu = false; onPromote() }, modifier = Modifier.testTag("goal.checkpoint.promote"))
                DropdownMenuItem(text = { Text("Move up") }, enabled = !first, onClick = { menu = false; onUp() }, modifier = Modifier.testTag("goal.checkpoint.up"))
                DropdownMenuItem(text = { Text("Move down") }, enabled = !last, onClick = { menu = false; onDown() }, modifier = Modifier.testTag("goal.checkpoint.down"))
                DropdownMenuItem(text = { Text("Remove") }, onClick = { menu = false; onRemove() }, modifier = Modifier.testTag("goal.checkpoint.remove"))
            }
        }
    }
}

@Composable private fun LinkGroup(
    type: GoalLinkType, title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, rows: List<ResolvedGoalLink>, readOnly: Boolean,
    onOpen: (ResolvedGoalLink) -> Unit, onUnlink: (ResolvedGoalLink) -> Unit,
) {
    // A group opens when its first link arrives, so a just-linked record is visible.
    var open by remember(type, rows.isEmpty()) { mutableStateOf(rows.isNotEmpty()) }
    Column(Modifier.fillMaxWidth().testTag("goal.group.${type.wire}")) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = Amb.colors.primary)
            Text(title, fontSize = AmbType.subheadline, color = Amb.colors.foreground, modifier = Modifier.padding(start = 12.dp).weight(1f))
            Text("${rows.size}", fontSize = AmbType.caption, color = Amb.colors.mutedForeground)
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.padding(start = 6.dp), tint = Amb.colors.mutedForeground)
        }
        if (open) rows.forEach { r ->
            Row(Modifier.fillMaxWidth().padding(start = 50.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable(enabled = r.available) { onOpen(r) }.padding(vertical = 10.dp).testTag("goal.link.${type.wire}")) {
                    Text(r.title ?: "Not available to you", fontSize = AmbType.subheadline, color = if (r.available) Amb.colors.foreground else Amb.colors.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val sub = listOfNotNull(r.location, r.detail, if (r.automatic) "From goal discussion" else null).joinToString(" · ").ifEmpty { if (r.available) null else "Removed, restricted or not synced yet" }
                    sub?.let { Text(it, fontSize = AmbType.caption, color = Amb.colors.mutedForeground) }
                }
                if (!readOnly && !r.automatic) IconButton(onClick = { onUnlink(r) }, modifier = Modifier.size(Amb.touchTarget).testTag("goal.unlink")) { Icon(Icons.Outlined.LinkOff, "Remove link to ${r.title ?: "this item"}") }
            }
        }
        if (type != GoalLinkType.FILE) HorizontalDivider(color = Amb.colors.border)
    }
}
