package studio.otherstuff.ambulando.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.core.briefing.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.sync.SyncPriority
import java.time.*
import java.time.format.DateTimeFormatter

/** Locally verified content is available independently of the workspace's online write readiness. */
@Composable internal fun rememberPersonalBriefing(model: AppModel): @Composable () -> Unit {
    val workspace = model.workspace ?: return {}
    val runtime = model.active ?: return {}
    val connection = runtime.connection
    val services = LocalAppServices.current
    val shown by rememberUpdatedState(LocalEditorActive.current)
    val contextEpoch = model.wikiContextEpoch
    val unlocked = services.unlocked && !model.viewLocked && !workspace.accessRemoved
    val authority = workspace.raw.obj("identity")
    fun current() = unlocked && model.active === runtime && model.activeEntry?.enabled == true &&
        model.wikiContextEpoch == contextEpoch && !model.viewLocked &&
        model.workspace?.let { !it.accessRemoved && it.raw.obj("identity") == authority } == true &&
        (model.identityState as? IdentityState.Unlocked)?.npub == connection.signerNpub

    val local = remember(runtime, contextEpoch, authority, unlocked) {
        BriefingLocalContent(runtime.store, connection, workspace, ::current)
    }
    var now by remember { mutableStateOf(Instant.now()) }
    val today = Briefing.today(now)
    var selected by rememberSaveable(runtime.boundary.id) { mutableStateOf<String?>(null) }
    val day = selected?.let(LocalDate::parse)?.coerceAtMost(today) ?: today
    var content by remember(local) { mutableStateOf<Briefing?>(null) }
    var loaded by remember(local) { mutableStateOf(false) }
    var failure by remember(local) { mutableStateOf<String?>(null) }
    val refreshes = remember(local) { Channel<Unit>(Channel.CONFLATED) }
    var refreshing by remember(local) { mutableStateOf(false) }

    LaunchedEffect(local) {
        while (true) {
            delay(30_000)
            val next = Instant.now()
            if (unlocked && shown && Briefing.today(now) != Briefing.today(next) && !refreshing) refreshes.trySend(Unit)
            now = next
        }
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val refreshActive by rememberUpdatedState(shown && resumed)
    LaunchedEffect(local, lifecycle) {
        if (!unlocked) return@LaunchedEffect
        val changes = runtime.store.changes.subscribe()
        try {
            suspend fun restore(): Briefing? {
                val epoch = local.epoch()
                val saved = withContext(Dispatchers.IO) { local.read() }
                return saved.takeIf { current() && local.epoch() == epoch }
            }
            content = restore()
            loaded = content != null
            var scheduledHead: String? = null
            var invalidatedLocation: BriefingLocation? = null
            coroutineScope {
                launch {
                    snapshotFlow { refreshActive }.collect { active ->
                        if (active) {
                            now = Instant.now()
                            if (!refreshing) refreshes.trySend(Unit)
                        }
                    }
                }
                launch {
                    for (batch in changes) {
                        val relevant = batch.filter { it.workspaceId == null || it.workspaceId == workspace.id }
                        val authorityChanged = relevant.any { it.table == StoreTable.BRIEFING_AUTHORITY }
                        if (authorityChanged || relevant.any { it.table == StoreTable.ACCESS }) {
                            val cached = restore()
                            if (content != null && cached == null) {
                                if (authorityChanged) invalidatedLocation = content?.location
                                content = null
                                failure = "Your briefing is unavailable. Try refreshing."
                            } else if (cached != null && content == null) {
                                content = cached
                                loaded = true
                                failure = null
                            }
                        }
                        if (authorityChanged) refreshes.trySend(Unit)
                        if (relevant.any { it.table == StoreTable.FILES }) {
                            val shown = content
                            val head = shown?.location?.let {
                                runtime.store.reader.file(workspace.id, it.fileId)?.raw?.string("current_version_id")
                            }
                            if (head != null && head != shown?.version && head != scheduledHead) {
                                scheduledHead = head
                                refreshes.trySend(Unit)
                            }
                        }
                    }
                }
                for (ignored in refreshes) {
                    if (!refreshActive || !current()) continue
                    refreshing = true
                    val pinned = content?.location ?: invalidatedLocation
                    invalidatedLocation = null
                    val api = model.fileNappletAPI(connection, runtime.readTransport) {
                        if (!current()) throw CancellationException("Briefing workspace changed")
                    }
                    val requestEpoch = local.epoch()
                    try {
                        val result = runtime.engine.perform("daily-briefing", SyncPriority.VISIBLE) {
                            withContext(Dispatchers.IO) { local.refresh(api, pinned) }
                        }
                        if (current()) {
                            val latest = if (requestEpoch == local.epoch()) result else restore()
                            if (current()) {
                                content = latest
                                loaded = true
                                failure = null
                            }
                        }
                    } catch (e: CancellationException) {
                        // The scheduler may discard a stale answer independently of the Home scope.
                        currentCoroutineContext().ensureActive()
                    } catch (e: Exception) {
                        if (current()) {
                            if (!briefingTemporarilyUnavailable(e)) content = null
                            if (content == null) failure = "Your briefing is unavailable. Try refreshing."
                            loaded = true
                        }
                    } finally {
                        refreshing = false
                    }
                }
            }
        } finally {
            changes.cancel()
        }
    }
    return { PersonalDailyBriefing(
        if (unlocked) content else null,
        loaded && unlocked,
        if (unlocked) failure else "Unlock this workspace to read your briefing.",
        day, today, Briefing.pending(now),
        onDay = { selected = if (it == today) null else it.toString() },
        onRefresh = { if (unlocked && !refreshing) refreshes.trySend(Unit) },
    ) }
}

private val briefingTimeFormat = DateTimeFormatter.ofPattern("h:mm a")
private val briefingDateFormat = DateTimeFormatter.ofPattern("d MMM uuuu")

@Composable internal fun PersonalDailyBriefing(
    content: Briefing?,
    loaded: Boolean,
    failure: String?,
    day: LocalDate,
    today: LocalDate,
    pending: Boolean,
    onDay: (LocalDate) -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = Amb.colors
    val entry = content?.entries?.get(day)
    val latest = content?.entries?.keys?.filter { it < day }?.maxOrNull()
    var collapsed by rememberSaveable(day.toString()) { mutableStateOf(false) }
    val shape = RoundedCornerShape(Amb.radiusPanel)
    val generatedTime = remember(entry?.generatedAt) {
        entry?.generatedAt?.atZone(ZoneId.systemDefault())?.format(briefingTimeFormat)?.lowercase()
    }
    val initial = content?.authorName?.trim()?.firstOrNull()?.uppercase() ?: "R"

    Column(
        Modifier.fillMaxWidth()
            .background(colors.briefingSurface, shape)
            .border(1.dp, colors.border, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .testTag("home.briefing"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier.size(22.dp).background(colors.monogram, RoundedCornerShape(5.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(initial, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = colors.monogramForeground)
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Daily briefing",
                        fontSize = AmbType.subheadline,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (generatedTime != null) {
                        Text("· $generatedTime", fontSize = AmbType.caption, color = colors.mutedForeground, maxLines = 1)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.testTag("home.briefing.private"),
                ) {
                    Icon(Icons.Outlined.Lock, contentDescription = null, tint = colors.mutedForeground, modifier = Modifier.size(11.dp))
                    Text("Only you", fontSize = AmbType.caption2, color = colors.mutedForeground, maxLines = 1)
                }
            }
            IconButton(
                onClick = { collapsed = !collapsed },
                modifier = Modifier.testTag("home.briefing.collapse"),
            ) {
                Icon(
                    if (collapsed) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess,
                    contentDescription = if (collapsed) "Expand daily briefing" else "Collapse daily briefing",
                    tint = colors.mutedForeground,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        if (collapsed) {
            val preview = when {
                failure != null -> failure
                !loaded -> "Loading your briefing…"
                entry != null -> entry.paragraphs.firstOrNull() ?: "Daily briefing"
                day == today && pending -> "Your morning briefing is due at 05:30 Perth."
                day == today -> "Today’s briefing hasn’t arrived yet."
                else -> "No briefing was saved for this day."
            }
            Text(
                preview,
                color = colors.secondaryForeground,
                fontSize = AmbType.footnote,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable { collapsed = false }.testTag("home.briefing.preview"),
            )
        } else {
            when {
                failure != null -> Text(failure, color = colors.mutedForeground, fontSize = AmbType.footnote, modifier = Modifier.testTag("home.briefing.unavailable"))
                !loaded -> Text("Loading your briefing…", color = colors.mutedForeground, fontSize = AmbType.footnote, modifier = Modifier.testTag("home.briefing.loading"))
                entry != null -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        entry.paragraphs.forEach {
                            Text(
                                it,
                                color = colors.secondaryForeground,
                                fontSize = AmbType.footnote,
                                lineHeight = 19.sp,
                                modifier = Modifier.testTag("home.briefing.paragraph"),
                            )
                        }
                    }
                }
                else -> {
                    Text(
                        if (day == today && pending) "Your morning briefing is due at 05:30 Perth."
                        else if (day == today) "Today’s briefing hasn’t arrived yet."
                        else "No briefing was saved for this day.",
                        color = colors.mutedForeground,
                        fontSize = AmbType.footnote,
                        modifier = Modifier.testTag("home.briefing.empty"),
                    )
                    if (latest != null) TextButton(onClick = { onDay(latest) }, modifier = Modifier.testTag("home.briefing.stale")) {
                        Text("Read the previous briefing · $latest")
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { onDay(day.minusDays(1)) }, modifier = Modifier.testTag("home.briefing.prev")) {
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Previous day", modifier = Modifier.size(18.dp))
                    }
                    Text(
                        if (day == today) "Today" else day.format(briefingDateFormat),
                        fontSize = AmbType.caption,
                        fontWeight = FontWeight.Medium,
                        color = colors.foreground,
                        modifier = Modifier.padding(horizontal = 2.dp).testTag("home.briefing.day"),
                    )
                    IconButton(onClick = { onDay(day.plusDays(1)) }, enabled = day < today, modifier = Modifier.testTag("home.briefing.next")) {
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Next day", modifier = Modifier.size(18.dp))
                    }
                    if (day != today) TextButton(onClick = { onDay(today) }, modifier = Modifier.testTag("home.briefing.today")) { Text("Today") }
                }
                IconButton(onClick = onRefresh, modifier = Modifier.testTag("home.briefing.refresh")) {
                    Icon(Icons.Outlined.Refresh, "Refresh briefing", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
