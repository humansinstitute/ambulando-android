package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.app.ui.theme.GeistMono
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.sync.refreshAttentionPreference
import studio.otherstuff.ambulando.core.sync.setAttentionType
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.background.BackgroundScheduler
import studio.otherstuff.ambulando.app.ui.onboarding.shortNpub
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.AppearancePreference
import studio.otherstuff.ambulando.app.ui.work.FormDivider
import studio.otherstuff.ambulando.app.ui.work.FormGroup
import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.managedai.ManagedAiCredit
import studio.otherstuff.ambulando.core.managedai.ManagedAiCreditError
import studio.otherstuff.ambulando.core.managedai.ManagedAiCreditReader
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.loadNotificationPreferences
import studio.otherstuff.ambulando.core.sync.NotificationPreferenceResult
import studio.otherstuff.ambulando.core.sync.setNotificationInbox

@Composable internal fun NativeSettings(model: AppModel, onManage: (() -> Unit)? = null, done: () -> Unit) {
    val context = LocalContext.current
    val amb = studio.otherstuff.ambulando.app.ui.theme.Amb.colors
    val syncStatus by model.engine.status.collectAsState()
    val failing by model.transport.failing.collectAsState()
    var background by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf(true) }
    var hosted by remember { mutableStateOf(false) }
    var topup by remember { mutableStateOf(false) }
    var showQueue by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (showQueue) { LocalQueueScreen(model, onBack = { showQueue = false }); return }
    if (topup) { studio.otherstuff.ambulando.app.ui.onboarding.TopupFlow(model, onClose = { topup = false }); return }
    if (hosted) { studio.otherstuff.ambulando.app.ui.onboarding.InvitedOnboardingFlow(model, model.connection?.origin, onConnected = { hosted = false }, onClose = { hosted = false }); return }
    LaunchedEffect(model) { background = model.identity.backgroundReadEnabled(); profiles = studio.otherstuff.ambulando.core.profiles.ProfileSync.isEnabled(model.catalog) }
    val c = model.connection
    val w = model.workspace
    val people by remember(c?.id, w?.id) { model.store.liveQuery({ it.workspaceId == w?.id || it.table == StoreTable.PROFILES }) { if (c != null && w != null) model.store.reader.people(c.id, w.id) else null } }.collectAsState(null)
    val npub = model.identityState?.npub
    var billing by remember(npub, model.identityState) { mutableStateOf(false) }
    if (billing && npub != null && model.identityState is IdentityState.Unlocked) {
        BillingScreen(npub, close = { billing = false }) { before ->
            val publicKey = requireNotNull(NostrKeys.publicKeyHex(npub))
            model.sharedEngine.perform("managed-ai-usage:$npub:$before") {
                ManagedAiCreditReader(model.transport).usage(npub, { model.identity.signUnlockedFor(publicKey, it) }, before)
            }
        }
        return
    }
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<PreferencePage?>(null) }
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val available = PreferencePage.entries.filter {
        when (it) {
            PreferencePage.Manage -> onManage != null && w != null && c != null
            PreferencePage.Chief, PreferencePage.Attention -> w != null && c != null
            PreferencePage.Connection -> c != null
            PreferencePage.Hosted -> !BuildConfig.GRANDPARENT_CHAT
            PreferencePage.Credit -> !BuildConfig.GRANDPARENT_CHAT && model.identityState is IdentityState.Unlocked && npub != null
            else -> true
        }
    }
    val selected = page?.takeIf { it in available }
    androidx.activity.compose.BackHandler(onBack = done)
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize().background(amb.canvas).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().background(amb.background).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Settings", style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = done, modifier = Modifier.testTag("settings.done")) { Text("Done", fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold) }
        }
        PreferencePanes(selected != null, { page = null }, index = {
            Column(Modifier.verticalScroll(scroll).padding(bottom = 24.dp)) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(16.dp).testTag("settings.search"),
                    singleLine = true, label = { Text("Search settings") })
                val results = available.filter { it.matches(query) }
                if (results.isEmpty()) Text("No matching settings", Modifier.padding(16.dp))
                results.groupBy { it.group }.forEach { (group, pages) ->
                    studio.otherstuff.ambulando.app.ui.work.GroupedHeader(group)
                    pages.forEachIndexed { i, item ->
                        studio.otherstuff.ambulando.app.ui.work.GroupedRow(i == 0, i == pages.lastIndex,
                            onClick = { page = item }, chevron = true, tag = "settings.page.$item") {
                            studio.otherstuff.ambulando.app.ui.work.RowGlyph(item.icon, amb.primaryText)
                            Column {
                                Text(item.title, color = if (selected == item) amb.primaryText else amb.foreground,
                                    style = MaterialTheme.typography.titleSmall)
                                Text(item.hint, color = amb.mutedForeground, fontSize = AmbType.caption)
                            }
                        }
                    }
                }
            }
        }) {
            key(selected) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                    if (selected == PreferencePage.Profile) {
                        if (npub != null) {
                            val me = people?.person(npub)
                            FormGroup("Profile") {
                                Row(Modifier.padding(16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    if (me != null) studio.otherstuff.ambulando.app.ui.nav.PersonAvatar(me, 52.dp)
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(me?.name ?: "You", fontSize = AmbType.body, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = amb.foreground)
                                        Text(nameSourceLine(me), fontSize = AmbType.caption, color = amb.mutedForeground)
                                        Text(shortNpub(npub), fontSize = AmbType.caption, color = amb.mutedForeground, fontFamily = studio.otherstuff.ambulando.app.ui.theme.GeistMono)
                                    }
                                }
                            }
                        }
                        FormGroup("Nostr profiles", "Names and pictures from people's public Nostr profiles are saved on this device and shown offline. Profiles are read from relay.primal.net, nos.lol and purplepag.es, as in the web app, and each picture is fetched from the address in the profile, which sees this device's network address. Nothing is signed or sent with them. Turning this off stops all of these requests; saved names and pictures stay until you disconnect.") {
                            SettingsToggle("Public Nostr profiles", profiles, "settings.profiles.toggle") { on -> profiles = on; model.setPublicProfiles(on) }
                        }
                    }
                    if (selected == PreferencePage.Appearance) {
                        FormGroup("Appearance") {
                            Column(Modifier.fillMaxWidth().padding(16.dp).background(amb.canvas).padding(16.dp)) {
                                Text("Preview", color = amb.primaryText, style = MaterialTheme.typography.labelLarge)
                                Text("Ambulando", color = amb.foreground, style = MaterialTheme.typography.headlineSmall)
                                Text("Your theme applies immediately.", color = amb.mutedForeground)
                            }
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(12.dp)) {
                                AppearancePreference.entries.forEachIndexed { index, value ->
                                    SegmentedButton(selected = model.appearance == value, onClick = { model.appearance = value; model.act { model.catalog.writer.setState("settings.appearance", value.name) } },
                                        shape = SegmentedButtonDefaults.itemShape(index, AppearancePreference.entries.size), modifier = Modifier.testTag("settings.appearance.${value.name}")) {
                                        Text(value.name.lowercase().replaceFirstChar { it.uppercase() })
                                    }
                                }
                            }
                        }
                    }
                    if (selected == PreferencePage.Navigation) {
                        FormGroup("Sections", "Chat and Agents are visible by default. Turn on Context to show it in navigation. Conversations still open from Deck and notifications.") {
                            SettingsToggle("Show Chat in navigation", model.showChat, "settings.sections.chat") { model.showChat = it; model.act { model.catalog.writer.setState("settings.chat", it.toString()) } }
                            FormDivider()
                            SettingsToggle("Agents", model.showAgents, "settings.sections.agents") { model.showAgents = it; model.act { model.catalog.writer.setState("settings.agents", it.toString()) } }
                            FormDivider()
                            SettingsToggle("Context", model.showContext, "settings.sections.context") { model.showContext = it; model.act { model.catalog.writer.setState("settings.context", it.toString()) } }
                        }
                    }
                    if (selected == PreferencePage.Notifications) {
                        FormGroup("Notifications") { Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            studio.otherstuff.ambulando.app.push.PushSettings(model)
                            NativeNotificationSettings(model)
                        } }
                    }
                    if (selected == PreferencePage.Documents) {
                        FormGroup("Documents", "Choose how existing documents open. You can still switch between View and Edit inside a document.") {
                            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text("Open documents in", Modifier.weight(1f), color = amb.foreground)
                                listOf(false to "View", true to "Edit").forEach { (edit, label) ->
                                    FilterChip(model.documentOpensInEdit == edit, { model.documentOpensInEdit = edit; model.act { model.catalog.writer.setState("settings.documentOpening", if (edit) "edit" else "view") } },
                                        { Text(label) }, Modifier.padding(start = 8.dp).testTag("settings.documentOpening.$label"))
                                }
                            }
                        }
                    }
                    if (selected == PreferencePage.Identity) {
                        FormGroup("Identity") {
                            SettingsValue("Public key", npub?.let(::shortNpub) ?: "None")
                            if (model.identityState is studio.otherstuff.ambulando.core.crypto.IdentityState.Unlocked) { FormDivider(); SettingsAction("Lock now", tag = "settings.lock") { model.lock(); done() } }
                            if (npub != null) { FormDivider(); SettingsAction("Remove identity from this device", destructive = true, tag = "settings.remove") { remove = true } }
                        }
                    }
                    if (selected == PreferencePage.Manage) {
                        if (onManage != null && w != null && c != null) FormGroup("Workspace") {
                            SettingsAction("Manage Workspace", tag = "settings.manage", onClick = onManage)
                            FormDivider()
                            Text(w.label, fontSize = AmbType.caption, color = amb.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                        }
                    }
                    if (selected == PreferencePage.Connection) {
                        if (c != null) FormGroup("Connection") {
                            SettingsValue("NStack", c.origin)
                            FormDivider(); SettingsValue("Transport", connectionTransportLabel(c.origin))
                            FormDivider(); SettingsValue("Workspaces", "${model.workspaces.size}")
                            FormDivider(); SettingsValue("Status", studio.otherstuff.ambulando.core.sync.connectionStatus(failing, syncStatus), tag = "settings.status")
                            FormDivider(); SettingsAction("Retry", tag = "settings.retry") { model.retryConnection() }
                            FormDivider(); SettingsAction("Disconnect and remove downloaded history", destructive = true, tag = "settings.disconnect") { confirm = true }
                        }
                        FormGroup("Diagnostics", "Diagnostics stay on this device until you choose to share. The newest 300 entries are kept in private app storage until replaced or cleared. No keys, tokens, message text or user identifiers are included.") {
                            SettingsAction("Export diagnostics", tag = "settings.diagnostics.export") { model.exportDiagnostics() }
                            FormDivider(); SettingsAction("Clear diagnostics", tag = "settings.diagnostics.clear") { model.clearDiagnostics() }
                        }
                    }
                    if (selected == PreferencePage.Hosted) {
                        if (!BuildConfig.GRANDPARENT_CHAT) FormGroup("Hosted workspace", "Set up a workspace on an NStack with an invitation, using the identity on this device. Payment is confirmed by the NStack itself, never by returning to the app.") {
                            SettingsAction("Set up with an invitation", tag = "settings.hosted") { hosted = true }
                            FormDivider(); SettingsAction("Add credit to your hosted account", tag = "settings.topup") { topup = true }
                        }
                    }
                    if (selected == PreferencePage.Credit) {
                        if (!BuildConfig.GRANDPARENT_CHAT && model.identityState is IdentityState.Unlocked && npub != null) {
                            key(npub) { ManagedAiCreditSettings(model, npub) { billing = true } }
                        }
                    }
                    if (selected == PreferencePage.Voice) {
                        FormGroup("Ambulando Voice") { Column(Modifier.padding(16.dp)) { studio.otherstuff.ambulando.app.garmin.GarminSetup(model) } }
                    }
                    if (selected == PreferencePage.Background) {
                        FormGroup("Background", "Optional background reads use a GET-only credential. Android decides when refresh can run. Lock now revokes it.") {
                            SettingsToggle("Refresh while locked", background, "settings.backgroundRefresh") { on -> model.act {
                                val conn = model.connection ?: return@act
                                if (on) {
                                    model.identity.enableBackgroundRead(studio.otherstuff.ambulando.core.transport.TowerOrigin(conn.origin), model.workspaces.filter { !it.accessRemoved }.map { it.id })
                                    if (!model.environment.isSample) BackgroundScheduler.scheduleRefresh(context)
                                } else { model.identity.disableBackgroundRead(); BackgroundScheduler.cancelRefresh(context) }
                                background = on
                            } }
                        }
                    }
                    if (selected == PreferencePage.Chief) PersonalChiefSettings(model)
                    if (selected == PreferencePage.Attention) {
                        NativeAttentionSettings(model)
                    }
                    if (selected == PreferencePage.About) {
                        FormGroup("About") {
                            SettingsValue("Version", BuildConfig.VERSION_NAME, "settings.version")
                            FormDivider(); SettingsValue("Build", "${BuildConfig.VERSION_CODE}", "settings.build")
                            FormDivider(); SettingsValue("Platform", "Android", "settings.platform")
                        }
                    }
                    if (selected == PreferencePage.Advanced) {
                        FormGroup("Local queue", "Inspect pending or stalled messages and failed uploads saved on this device, even while offline or when workspace refresh fails.") {
                            SettingsAction("See queue", tag = "settings.advanced.queue") { showQueue = true }
                        }
                        FormGroup("Advanced") {
                            studio.otherstuff.ambulando.app.fips.BundledFipsControls()
                            Text("FIPS can use Ambulando’s bundled VPN or the explicitly selected enrolled Nostr Browser provider, with native peer approval. Notifications are read from NStack's inbox.", fontSize = AmbType.caption, color = amb.mutedForeground, modifier = Modifier.padding(16.dp))
                        }
                    }
                }
            }
        }
    }
    if (remove) AlertDialog(onDismissRequest = { remove = false }, title = { Text("Remove identity?") }, text = { Text("This deletes the local identity, history, drafts and unsent work. Keep your own backup before proceeding.") }, confirmButton = { TextButton(onClick = { model.removeIdentity(); done() }) { Text("Remove") } }, dismissButton = { TextButton(onClick = { remove = false }) { Text("Cancel") } })
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Disconnect this NStack?") }, text = { Text("This NStack's workspaces, drafts and unsent work are removed from the app and move to a private recovery folder it does not read. Removing the identity deletes that folder too.") }, confirmButton = {
        TextButton(onClick = { model.disconnect(); confirm = false; done() }) { Text("Disconnect") }
    }, dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}

private fun nameSourceLine(me: studio.otherstuff.ambulando.core.profiles.PersonDisplay?): String = when (me?.nameSource) {
    studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.WORKSPACE -> "Your name in this workspace"
    studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.AGENT -> "Agent name in this workspace"
    studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.MESSAGE -> "Name from NStack"
    studio.otherstuff.ambulando.core.profiles.PersonDisplay.NameSource.NOSTR -> "From your public Nostr profile"
    else -> "No name in this workspace or your public profile"
}

@Composable private fun SettingsValue(label: String, value: String, tag: String? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 16.dp, vertical = 8.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.foreground)
        Spacer(Modifier.width(12.dp))
        Text(value, color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.mutedForeground, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable private fun SettingsAction(label: String, destructive: Boolean = false, tag: String, onClick: () -> Unit) {
    val amb = studio.otherstuff.ambulando.app.ui.theme.Amb.colors
    Text(label, color = if (destructive) amb.destructive else amb.primary, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
        .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick).testTag(tag).padding(horizontal = 16.dp, vertical = 12.dp))
}

@Composable private fun SettingsToggle(label: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.foreground)
        Switch(checked, onChange, Modifier.testTag(tag))
    }
}

@Composable private fun NativeNotificationSettings(model: AppModel) {
    val c = model.connection ?: return
    val w = model.workspace ?: return
    var state by remember(c.id, w.id) { mutableStateOf<studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState>(studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    val sync by remember(c.id, w.id) { model.store.liveQuery({ it.table == StoreTable.NOTIFICATIONS }) { model.store.reader.notificationSync(c.id, w.id) } }.collectAsState(null)
    // A new rules revision on the inbox copy means the person's rules changed (this device or another): read them again.
    LaunchedEffect(c.id, w.id, attempt, sync?.state, sync?.rulesRevision) {
        val phase = sync?.state
        if (phase == NotificationSyncState.Phase.UNSUPPORTED) { state = studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.NotSupported; return@LaunchedEffect }
        if (phase == NotificationSyncState.Phase.ACCESS_LOST || model.identityState !is studio.otherstuff.ambulando.core.crypto.IdentityState.Unlocked) { state = studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.Failed("Unlock to load these settings."); return@LaunchedEffect }
        state = try {
            studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.Ready(model.sync.loadNotificationPreferences(c, w), sync?.inboxStartedAt)
        } catch (e: studio.otherstuff.ambulando.core.transport.TowerError.Http) {
            if (e.status == 404 || e.status == 501 || e.status == 405) studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.NotSupported
            else studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.Failed(studio.otherstuff.ambulando.core.transport.ConnectionFailure.userMessage(e) ?: "Unexpected error")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.Failed(studio.otherstuff.ambulando.core.transport.ConnectionFailure.userMessage(e) ?: "Unexpected error")
        }
    }
    studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsContent(state, sync?.state, object : studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsActions {
        override fun setInbox(category: studio.otherstuff.ambulando.core.transport.NotificationCategoryInfo, on: Boolean) {
            val ready = state as? studio.otherstuff.ambulando.app.ui.notifications.NotificationSettingsState.Ready ?: return
            state = ready.copy(saving = true)
            model.act {
                state = try {
                    when (val result = model.sync.setNotificationInbox(c, w, category, on, ready.preferences)) {
                        is NotificationPreferenceResult.Saved -> {
                            // The inbox is filtered by these rules: refresh it now rather than at the next hint.
                            model.refreshNotifications()
                            ready.copy(preferences = result.preferences, saving = false)
                        }
                        is NotificationPreferenceResult.Conflict -> {
                            model.showNotificationMessage("These settings were changed on another device. The latest are shown; choose again to apply your change.")
                            ready.copy(preferences = result.preferences, saving = false)
                        }
                        is NotificationPreferenceResult.Rejected -> {
                            model.showNotificationMessage("NStack did not accept that change. The current settings are shown.")
                            ready.copy(preferences = result.preferences, saving = false)
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                    model.showNotificationMessage("Could not save that setting: " + studio.otherstuff.ambulando.core.transport.ConnectionFailure.userMessage(e)); ready.copy(saving = false)
                }
            }
        }
        override fun reload() { attempt += 1 }
    })
}

@Composable private fun NativeAttentionSettings(model: AppModel) {
    val c = model.connection ?: return
    val w = model.workspace ?: return
    val state by remember(c.id, w.id) { model.store.liveQuery({ it.table == StoreTable.APP_STATE }) {
        model.store.reader.attentionPreference(c.id, w.id)
    } }.collectAsState(studio.otherstuff.ambulando.core.sync.AttentionPreferenceState())
    LaunchedEffect(c.id, w.id) { model.sync.refreshAttentionPreference(c, w, force = true) }
    FormGroup("Unread and Mentions", "Choose item types for unread activity, mentions and their badges in this workspace. The same choice syncs across your devices. Hidden items stay unread; all-record views and direct links stay available.") {
        listOf("chat" to "Chats", "document" to "Documents", "task" to "Tasks", "file" to "Files", "other" to "Other notifications").forEach { (kind, label) ->
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.foreground)
                Switch(state.types.includes(kind), { on -> model.act { model.sync.setAttentionType(c, w, kind, on) } },
                    Modifier.testTag("settings.attentionTypes.$kind"), enabled = state.editable)
            }
        }
        val message = state.message ?: when {
            !state.ready -> "Connect to load these settings before choosing."
            !state.types.supported -> "These settings use a newer format. Update the app before changing them."
            else -> null
        }
        message?.let { Text(it, Modifier.padding(16.dp), color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.mutedForeground) }
        TextButton(onClick = { model.act { model.sync.refreshAttentionPreference(c, w, force = true) } }) { Text("Refresh settings") }
    }
}

/** Use the exact transport parser used by shared I/O; malformed protected endpoints remain invalid. */
internal fun connectionTransportLabel(origin: String): String = try {
    if (studio.otherstuff.ambulando.core.transport.TowerOrigin(origin).isFips) "Shared FIPS + NIP-98" else "HTTPS + NIP-98"
} catch (_: Exception) { "Invalid connection endpoint" }

@Composable internal fun ManagedAiCreditSettings(model: AppModel, npub: String, agentControls: (@Composable () -> Unit)? = null, open: (() -> Unit)? = null) {
    var request by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var balance by remember { mutableStateOf<ManagedAiCredit?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(request) {
        if (request == 0) return@LaunchedEffect
        try {
            val publicKey = requireNotNull(NostrKeys.publicKeyHex(npub))
            balance = model.sharedEngine.perform("managed-ai-credit:$npub") {
                ManagedAiCreditReader(model.transport).read(npub) { model.identity.signUnlockedFor(publicKey, it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ManagedAiCreditError) {
            error = e.message
        } catch (_: Exception) {
            error = "Could not check managed AI credit. Try again."
        } finally {
            loading = false
        }
    }
    val footer = if (open == null) {
        "Credit is shared across your account. Only the host can confirm permission changes."
    } else "Available credit for managed inference on your account."
    FormGroup("Managed Tinfoil", footer) {
        if (open == null) {
            SettingsValue("Credit profile", "You (owner)")
            agentControls?.invoke()
        } else {
            SettingsAction("AI Usage & Billing", tag = "settings.billing", onClick = open)
        }
        FormDivider()
        balance?.let {
            SettingsValue("Available credit", it.available, "settings.managedAi.balance")
            when (it.admission) {
                ManagedAiCredit.Admission.READY -> Unit
                ManagedAiCredit.Admission.INSUFFICIENT_CREDIT -> SettingsValue("Model access", "Insufficient credit")
                ManagedAiCredit.Admission.DEBT -> SettingsValue("Model access", "Account balance due")
            }
        }
        error?.let { Text(it, modifier = Modifier.padding(horizontal = 16.dp)) }
        TextButton(
            enabled = !loading,
            onClick = {
                loading = true
                balance = null
                error = null
                request++
            },
            modifier = Modifier.padding(horizontal = 4.dp).testTag("settings.managedAi.check"),
        ) { Text(if (loading) "Checking credit…" else "Check credit") }
    }
}

@Composable internal fun rememberPersonalChief(model: AppModel): studio.otherstuff.ambulando.core.transport.MemberRecord? {
    val runtime = model.active ?: return null
    val c = runtime.connection
    val w = runtime.workspace
    return key(runtime.boundary.id) {
        val agent by remember(runtime) {
            runtime.store.liveQuery({ it.table == StoreTable.APP_STATE || it.workspaceId == w.id }) {
                runtime.store.reader.personalAgent(c, w)
            }
        }.collectAsState(null)
        agent.takeIf { !w.accessRemoved && model.identityState?.npub == c.signerNpub }
    }
}

@Composable internal fun PersonalChiefSettings(model: AppModel) {
    val runtime = model.active ?: return
    val c = runtime.connection
    val w = runtime.workspace
    key(runtime.boundary.id) {
        val snapshot by remember(runtime) {
            runtime.store.liveQuery({ it.table == StoreTable.APP_STATE || it.workspaceId == w.id }) {
                runtime.store.reader.personalChief(c, w) to runtime.store.reader.members(w.id).filter { it.isAgent }
            }
        }.collectAsState(AttentionPreferenceState() to emptyList())
        val (state, agents) = snapshot
        val current = agents.singleOrNull { it.npub == state.selectedChief() }
        LaunchedEffect(runtime) { runtime.sync.refreshPersonalChief(c, w, force = true) }
        FormGroup("Your Chief of Staff", "Only for you in ${w.label}. Connect the agent separately in Inbox.") {
            Column(Modifier.padding(16.dp)) {
                Text(state.message ?: when {
                    !state.ready -> "Loading your choice…"
                    current != null -> current.label
                    state.selectedChief() != null -> "Agent unavailable"
                    else -> "No Chief of Staff selected"
                })
                if (state.ready && state.pending == null && !w.accessRemoved) {
                    suspend fun disconnect() {
                        check(model.active === runtime)
                        runtime.engine.perform("personal-inbox:assign:${runtime.boundary.id}", SyncPriority.USER) {
                            val inbox = model.personalInboxEngineFor(c, w, runtime.boundary, runtime.store)
                                ?: error("Inbox unavailable. Retry disconnect in Settings.")
                            inbox.disconnectExisting()
                        }
                    }
                    fun choose(npub: String?) = model.act {
                        check(model.active === runtime)
                        runtime.sync.setPersonalChief(c, w, npub, state.version)
                        if (npub == null) disconnect()
                    }
                    agents.sortedBy { it.label }.filter { it != current }.forEach { agent ->
                        TextButton(onClick = { choose(agent.npub) }) { Text("Choose ${agent.label} · ${shortNpub(agent.npub)}") }
                    }
                    if (state.row?.get("value") == kotlinx.serialization.json.JsonPrimitive("")) {
                        TextButton(onClick = { model.act { disconnect() } }) { Text("Retry Inbox disconnect") }
                    } else if (state.row != null) TextButton(onClick = { choose(null) }) { Text("Remove Chief of Staff") }
                    if (agents.isEmpty()) Text("No eligible agents available.")
                }
                TextButton(onClick = { model.act { runtime.sync.refreshPersonalChief(c, w, force = true) } }) { Text("Refresh") }
            }
        }
    }
}
