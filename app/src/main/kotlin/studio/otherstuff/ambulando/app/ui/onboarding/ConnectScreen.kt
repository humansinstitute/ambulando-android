package studio.otherstuff.ambulando.app.ui.onboarding

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
import androidx.compose.ui.platform.LocalContext
import android.graphics.BitmapFactory
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.lifecycle.withStateAtLeast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.EditorialStyle
import studio.otherstuff.ambulando.app.ui.theme.Notice
import studio.otherstuff.ambulando.app.ui.theme.NoticeTone
import studio.otherstuff.ambulando.app.ui.theme.PrimaryButton
import studio.otherstuff.ambulando.app.ui.theme.SecondaryButton
import studio.otherstuff.ambulando.app.ui.theme.ambCard

/** What the public nStack descriptor says, as shown before connecting. */
data class DescriptorSummaryModel(val towerStatus: String, val protocols: List<String>, val services: List<String>, val advertisesFips: Boolean)

/**
 * Add a workspace: one field takes a connection code or an address. A code is parsed the moment it arrives and shown as one
 * confirmation card (server, route, short identity) with a single Continue; an address goes straight to Continue. Continue
 * verifies the server over the route the code prefers, then hands over to workspace choice. A different route is only ever an
 * explicit tap, and a failed route never switches by itself. QR, image, discovery and invitations stay secondary.
 *
 * The code stays in saveable state, so the card survives the Activity being recreated during a system permission hand-off.
 */
@Composable
fun ConnectScreen(
    npub: String?,
    notice: String?,
    checkDescriptor: (suspend (origin: String) -> Result<DescriptorSummaryModel>)? = null,
    connectWorkspaceQr: (suspend (String, String) -> Unit)? = null,
    connectInstanceQr: (suspend (String, String) -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    joinEncrypted: (suspend (invitation: String, origin: String?) -> Unit)? = null,
    knownOriginForWorkspace: ((workspaceId: String) -> String?)? = null,
    resumeDrafts: List<studio.otherstuff.ambulando.core.store.CoreConnectionDraftSummary> = emptyList(),
    foundForAccount: @Composable ColumnScope.() -> Unit = {},
    otherWays: @Composable ColumnScope.() -> Unit = {},
    connect: suspend (origin: String) -> Unit,
) {
    val family = studio.otherstuff.ambulando.app.BuildConfig.GRANDPARENT_CHAT
    val amb = Amb.colors
    // Ordinary codes survive system consent. A private E1 invitation stays in account-scoped memory.
    var ordinaryInput by androidx.compose.runtime.saveable.rememberSaveable(npub) { mutableStateOf("") }
    var privateInput by remember(npub) { mutableStateOf<String?>(null) }
    var encryptedOriginInput by remember(npub) { mutableStateOf("") }
    val origin by androidx.compose.runtime.rememberUpdatedState(privateInput ?: ordinaryInput)
    // null = the route the code prefers. Only an explicit tap sets another one.
    var chosenMode by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val encrypted = privateInput != null
    val encryptedPreview = remember(origin) {
        if (encrypted && joinEncrypted != null) runCatching {
            studio.otherstuff.ambulando.core.e1.previewE1Invite(origin)
        }.getOrNull() else null
    }
    val resolvedEncryptedOrigin = remember(encryptedPreview, encryptedOriginInput) {
        val fromInvite = encryptedPreview?.origin
            ?: encryptedPreview?.workspaceId?.let { knownOriginForWorkspace?.invoke(it) }
        fromInvite ?: encryptedOriginInput.trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { studio.otherstuff.ambulando.core.transport.TowerOrigin(if ("://" in raw) raw else "https://$raw").url }.getOrNull()
        }
    }
    val intake = remember(origin, encryptedPreview) {
        if (encrypted) {
            if (encryptedPreview != null) ConnectionIntake.Empty
            else ConnectionIntake.Invalid("This encrypted invitation is invalid or unsupported in this app.")
        } else classifyConnectionInput(origin)
    }
    val mode = intake.preferred?.let { preferred -> chosenMode?.takeIf { it in intake.modes } ?: preferred }
    var descriptor by remember { mutableStateOf<DescriptorSummaryModel?>(null) }
    var checkError by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    // Kept until a connection succeeds, so FIPS diagnostics survive editing the field or cancelling the review.
    var fipsFailedOrigin by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var options by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var details by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var steps by remember { mutableStateOf<List<String>>(emptyList()) }
    fun accept(value: String) {
        val candidate = value.trim()
        val privateInvite = candidate.contains("#e1-invite=") || candidate.startsWith("WyJ3bS1lMS1pbnZpdGUi") ||
            (joinEncrypted != null && candidate.length >= 128 && candidate.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        privateInput = if (privateInvite) candidate else null
        if (!privateInvite) encryptedOriginInput = ""
        ordinaryInput = if (privateInvite) "" else value
        chosenMode = null
        descriptor = null
        checkError = null
        steps = emptyList()
    }
    fun acceptScan(value: String) {
        if (value.toByteArray().size > 8192) {
            checkError = "Connection QR is too large."
            return
        }
        accept(value)
        if (privateInput == null && classifyConnectionInput(value) in listOf(ConnectionIntake.Empty, ConnectionIntake.Incomplete)) {
            ordinaryInput = ""
            checkError = "This QR does not contain a supported workspace invitation or NStack connection code."
        }
    }
    val camera = rememberLauncherForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
        if (result.contents == null && result.originalIntent?.getBooleanExtra("MISSING_CAMERA_PERMISSION", false) == true) {
            checkError = "Camera permission denied. Choose a QR image or paste the connection code."
        }
        result.contents?.let(::acceptScan)
    }
    val latestIdentity by androidx.compose.runtime.rememberUpdatedState(npub)
    var vpnReturn by remember { mutableStateOf<kotlinx.coroutines.CompletableDeferred<Boolean>?>(null) }
    var endpointReturn by remember { mutableStateOf<kotlinx.coroutines.CompletableDeferred<Unit>?>(null) }
    var attempt by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // A checklist rather than a button chain: finished steps are ticked, the last one is running.
    fun step(text: String) { steps = steps + text }
    val vpnConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        vpnReturn?.complete(result.resultCode == android.app.Activity.RESULT_OK)
    }
    val fipsConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        // Return is only a wakeup: the exact provider request and fresh service proof are checked again.
        endpointReturn?.complete(Unit)
    }
    suspend fun runConnection(target: String, action: suspend () -> Unit) {
        val input = origin
        val selected = mode
        val signer = latestIdentity
        fun current() = origin == input && mode == selected && latestIdentity == signer
        suspend fun foreground() {
            lifecycle.withStateAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) { }
            check(current()) { "Connection selection changed. Review again." }
        }
        foreground()
        if (runCatching { studio.otherstuff.ambulando.core.transport.TowerOrigin(target).isFips }.getOrDefault(false) &&
            !studio.otherstuff.ambulando.app.fips.FipsRouteSelection.shared(context, target)) {
            check(android.os.Build.VERSION.SDK_INT >= 30) { "FIPS requires Android 11 or newer." }
            android.net.VpnService.prepare(context)?.let { permission ->
                step("Android will ask to allow a VPN. Ambulando uses it only to reach FIPS addresses.")
                val returned = kotlinx.coroutines.CompletableDeferred<Boolean>()
                vpnReturn = returned
                try { vpnConsent.launch(permission); check(returned.await()) { "VPN permission declined." } }
                finally { vpnReturn = null }
                foreground()
                check(android.net.VpnService.prepare(context) == null) { "VPN permission was not granted." }
            }
            step("Starting FIPS…")
            if (withContext(Dispatchers.IO) { studio.otherstuff.ambulando.app.fips.bundled.FipsSharedRuntime.refresh() } == null) {
                context.startForegroundService(android.content.Intent(context, studio.otherstuff.ambulando.app.fips.bundled.BundledFipsService::class.java))
                val ready = kotlinx.coroutines.withTimeoutOrNull(20_000) {
                    while (withContext(Dispatchers.IO) { studio.otherstuff.ambulando.app.fips.bundled.FipsSharedRuntime.refresh() } == null) {
                        check(current()) { "Connection selection changed." }
                        kotlinx.coroutines.delay(100)
                    }
                    true
                }
                if (ready != true) throw java.io.IOException("FIPS could not start. Check the connection options and try again.")
            }
        }
        studio.otherstuff.ambulando.app.fips.verifyWithEndpointApproval(
            current = ::current, foreground = ::foreground,
            verify = { step("Verifying the server's identity…"); action() },
            approve = { required ->
                val returned = kotlinx.coroutines.CompletableDeferred<Unit>()
                endpointReturn = returned
                try {
                    step("Next, approve this NStack address so Ambulando can reach it.")
                    check(launchConsentIfResumed(lifecycle, required) { intent ->
                        fipsConsent.launch(IntentSenderRequest.Builder(intent.intentSender).build())
                    }) { "Return to this screen to continue approval." }
                    returned.await()
                } finally { endpointReturn = null }
            },
        )
    }
    val qrImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            working = true
            try {
                val value = withContext(Dispatchers.IO) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
                    require(options.outWidth > 0 && options.outHeight > 0) { "Unreadable QR image" }
                    var sample = 1
                    while (maxOf(options.outWidth, options.outHeight) / sample > 2048) sample *= 2
                    options.inJustDecodeBounds = false; options.inSampleSize = sample
                    val bitmap = context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
                        ?: error("Unreadable QR image")
                    try {
                        decodeConnectionQr(bitmap)
                    } finally { bitmap.recycle() }
                }
                acceptScan(value)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { checkError = "Could not read a connection QR from that image. Paste the connection code or choose a clearer image." }
            finally { working = false }
        }
    }
    val twoStep = family && checkDescriptor != null
    var autoContinue by remember { mutableStateOf(false) }
    fun continueConnecting() {
        if (working) return
        val confirmedOrigin = origin
        val confirmed = intake
        val confirmedMode = mode
        val target = confirmed.origin(confirmedMode ?: "https")?.toString() ?: return
        working = true; checkError = null
        steps = listOf(if (confirmed.isCode) "Connection code is valid" else "Address is valid", "Connecting to ${serverLabel(confirmed.origin(confirmedMode ?: "https")!!)} over ${if (target.contains(".fips")) "FIPS" else "HTTPS"}…")
        attempt = scope.launch {
            try {
                runConnection(target) {
                    when (confirmed) {
                        is ConnectionIntake.Instance -> (connectInstanceQr ?: error("Connection codes are unavailable in this app.")).invoke(confirmedOrigin, confirmedMode!!)
                        is ConnectionIntake.Workspace -> (connectWorkspaceQr ?: error("Workspace codes are unavailable in this app.")).invoke(confirmedOrigin, confirmedMode!!)
                        is ConnectionIntake.Address -> if (twoStep) descriptor = checkDescriptor!!(confirmedOrigin).getOrThrow() else connect(confirmedOrigin)
                        else -> error("Nothing to connect")
                    }
                }
                fipsFailedOrigin = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                checkError = connectionFailureText(e)
                if (target.contains(".fips")) fipsFailedOrigin = target
            }
            finally { working = false; steps = emptyList() }
        }
    }
    androidx.compose.runtime.LaunchedEffect(autoContinue, origin) {
        // A tap on an unfinished setup is the explicit choice to continue it; the same checks run as for a pasted address.
        if (autoContinue && intake is ConnectionIntake.Address) { autoContinue = false; continueConnecting() }
    }
    fun cancelReview() { attempt?.cancel(); accept(""); chosenMode = null; descriptor = null; checkError = null; working = false; steps = emptyList(); options = false; details = false }
    androidx.activity.compose.BackHandler(enabled = intake.isCode || encrypted || working) {
        if (working) { attempt?.cancel(); working = false; steps = emptyList() } else cancelReview()
    }
    Column(
        Modifier.fillMaxSize().background(amb.background).verticalScroll(rememberScrollState()).imePadding().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Spacer(Modifier.height(32.dp))
        BrandHeader(npub?.let { "Signed in as ${shortNpub(it)}" })
        Column(Modifier.ambCard(amb), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (family) "Connect to your family" else "Add a workspace", style = EditorialStyle, color = amb.foreground)
            if (!intake.isCode && !encrypted) {
                Text(
                    if (family) "Enter the connection address your family gave you. We will check which family chats you can join." else "Paste a connection code or address. Ambulando shows the server it points to before anything connects.",
                    style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground,
                )
                OutlinedTextField(
                    value = origin, enabled = !working, singleLine = true, label = { Text("Paste a connection code") },
                    onValueChange = { accept(it) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = androidx.compose.ui.text.input.ImeAction.Go),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { if (intake is ConnectionIntake.Address) continueConnecting() }),
                    modifier = Modifier.fillMaxWidth().testTag("connect.origin"),
                )
            }
            if (encrypted) {
                if (encryptedPreview != null && joinEncrypted != null) {
                    val hostFromInviteOrConn = encryptedPreview.origin ?: knownOriginForWorkspace?.invoke(encryptedPreview.workspaceId)
                    Text("Join encrypted workspace", style = MaterialTheme.typography.titleMedium)
                    if (hostFromInviteOrConn != null) {
                        Text("Workspace ${encryptedPreview.workspaceId} on $hostFromInviteOrConn. Continue to verify the invitation with your signed-in account.")
                    } else {
                        Text("Workspace ${encryptedPreview.workspaceId}. Enter the NStack HTTPS address for this invitation, then continue to verify with your signed-in account.")
                        OutlinedTextField(
                            value = encryptedOriginInput,
                            enabled = !working,
                            singleLine = true,
                            label = { Text("NStack server address") },
                            onValueChange = { encryptedOriginInput = it; checkError = null },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                            modifier = Modifier.fillMaxWidth().testTag("connect.e1.origin"),
                        )
                    }
                    PrimaryButton("Join workspace", enabled = !working && resolvedEncryptedOrigin != null, onClick = {
                        val invitation = origin.trim()
                        val targetOrigin = resolvedEncryptedOrigin
                        working = true
                        checkError = null
                        attempt = scope.launch {
                            try {
                                joinEncrypted(invitation, targetOrigin)
                                accept("")
                                steps = listOf("Encrypted workspace joined")
                            } catch (e: CancellationException) { throw e }
                            catch (e: studio.otherstuff.ambulando.core.transport.TowerError.Http) {
                                checkError = when (e.status) {
                                    401, 403 -> "This account cannot redeem the invitation. Check the signed-in account with the inviter."
                                    404, 410 -> "The invitation is no longer available. Ask the inviter for a fresh link."
                                    else -> "The server could not accept the invitation. Check the link and try again."
                                }
                            }
                            catch (_: java.io.IOException) { checkError = "Joining needs a connection. Reconnect and try again." }
                            catch (_: Exception) { checkError = "Couldn’t verify this invitation. Check the account and link. Any existing join is preserved." }
                            finally { working = false }
                        }
                    })
                }
                SecondaryButton("Clear invitation", enabled = !working, onClick = ::cancelReview)
            }
            (intake as? ConnectionIntake.Invalid)?.let { Notice(NoticeTone.ERROR, it.message, Modifier.testTag("connect.invalid")) }
            if (intake.isCode && mode != null) {
                val target = intake.origin(mode)!!
                val title = (intake as? ConnectionIntake.Workspace)?.let { it.code.name } ?: serverLabel(target)
                Column(Modifier.fillMaxWidth().testTag("connect.review"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = amb.foreground)
                    (intake as? ConnectionIntake.Workspace)?.let { Text("on ${serverLabel(target)}", color = amb.mutedForeground) }
                    Text(routeSummary(mode, intake.preferred, intake.modes), modifier = Modifier.testTag("connect.route"))
                    val serverIdentity = (intake as? ConnectionIntake.Instance)?.code?.serviceNpub ?: (intake as? ConnectionIntake.Workspace)?.code?.serviceNpub
                    serverIdentity?.let { Text("Server identity …${it.takeLast(4)}", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground) }
                    Text(
                        if (intake is ConnectionIntake.Instance) "This code connects Ambulando to this NStack. It doesn't give access to a workspace."
                        else "Trust where this code came from before continuing. Your account must already have access to this workspace.",
                        style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground,
                    )
                }
            }
            val fipsRoute = (if (mode != null) intake.origin(mode) else (intake as? ConnectionIntake.Address)?.origin)?.takeIf { it.isFips }?.toString()
            if (steps.isNotEmpty()) Column(Modifier.testTag("connect.progress"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                steps.forEachIndexed { index, text -> Text((if (index == steps.lastIndex) "• " else "✓ ") + text, style = MaterialTheme.typography.bodySmall) }
            }
            checkError?.let { Notice(NoticeTone.ERROR, it, Modifier.testTag("connect.error")) }
            notice?.let { Notice(NoticeTone.ERROR, it) }
            descriptor?.let { if (family) Text("Connection found") else DescriptorSummary(it) }
            if (checkError != null && mode == "fips" && "https" in intake.modes) {
                Text("Ambulando didn't switch to another route.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                SecondaryButton("Use HTTPS instead", enabled = !working, modifier = Modifier.testTag("connect.useHttps"), onClick = { chosenMode = "https"; checkError = null })
            }
            // A failed FIPS attempt keeps its evidence one tap away at every stage, until a connection succeeds.
            val exportOrigin = fipsFailedOrigin ?: fipsRoute?.takeIf { notice != null }
            if (exportOrigin != null) studio.otherstuff.ambulando.app.fips.FipsDiagnosticsExport(exportOrigin)
            // The installed build is part of every failure report; the FIPS report above already shows it.
            else if (checkError != null || notice != null) Text(studio.otherstuff.ambulando.app.fips.installedBuildLabel(), style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground, modifier = Modifier.testTag("connect.build"))
            if (working) PrimaryButton("Cancel connecting", onClick = { attempt?.cancel(); working = false; steps = emptyList() }, modifier = Modifier.testTag("connect.cancelAttempt"))
            else if (intake.isCode || intake is ConnectionIntake.Address) {
                val label = if (checkError != null) "Try again" else if (twoStep && descriptor == null) "Check connection" else "Continue"
                PrimaryButton(label, modifier = Modifier.testTag("connect.continue"), onClick = {
                    if (twoStep && descriptor != null) {
                        working = true
                        scope.launch {
                            try { connect(origin) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { checkError = connectionFailureText(e) }
                            finally { working = false }
                        }
                    } else continueConnecting()
                })
            }
            if (intake.isCode) {
                androidx.compose.material3.TextButton(onClick = { options = !options }, modifier = Modifier.testTag("connect.options")) { Text(if (options) "Hide connection options" else "Connection options") }
                if (options) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (intake.modes.size > 1) {
                        Text("Route", style = MaterialTheme.typography.labelLarge)
                        intake.modes.forEach { m ->
                            SecondaryButton((if (mode == m) "✓ " else "") + routeLabel(m) + if (m == intake.preferred) " (preferred)" else "", enabled = !working,
                                modifier = Modifier.testTag("connect.route.$m"), onClick = { chosenMode = m; checkError = null })
                        }
                    }
                    Text("Ambulando never switches route on its own. If this one fails you can choose another.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                    if (fipsRoute != null) {
                        Text("FIPS connects only mesh addresses for Ambulando. Android permits one VPN at a time.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                        studio.otherstuff.ambulando.app.fips.BundledFipsControls(fipsRoute)
                    }
                }
                androidx.compose.material3.TextButton(onClick = { details = !details }, modifier = Modifier.testTag("connect.details")) { Text(if (details) "Hide technical details" else "Technical details") }
                if (details && mode != null) Text(buildString {
                    append("Address: ${intake.origin(mode)}")
                    (intake as? ConnectionIntake.Instance)?.let { append("\nServer identity: ${it.code.serviceNpub}") }
                    (intake as? ConnectionIntake.Workspace)?.let { append("\nServer identity: ${it.code.serviceNpub}\nWorkspace: ${it.code.workspaceId}\nWorkspace identity: ${it.code.authority}") }
                }, style = MaterialTheme.typography.bodySmall)
                SecondaryButton("Cancel", enabled = true, modifier = Modifier.testTag("connect.cancelReview"), onClick = ::cancelReview)
            } else {
                if (fipsRoute != null) {
                    Text("FIPS connects only mesh addresses for Ambulando. Android permits one VPN at a time.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                    var advanced by remember { mutableStateOf(false) }
                    androidx.compose.material3.TextButton(onClick = { advanced = !advanced }) { Text("Connection options") }
                    if (advanced) studio.otherstuff.ambulando.app.fips.BundledFipsControls(fipsRoute)
                }
                SecondaryButton("Scan QR code", enabled = !working, modifier = Modifier.testTag("connect.camera"), onClick = {
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) camera.launch(connectionScanOptions())
                })
                SecondaryButton("Choose QR image…", enabled = !working, modifier = Modifier.testTag("connect.image"), onClick = { qrImage.launch("image/*") })
                resumeDrafts.forEach { draft ->
                    val label = runCatching { serverLabel(studio.otherstuff.ambulando.core.transport.TowerOrigin(draft.origin)) }.getOrDefault(draft.origin)
                    SecondaryButton("Continue setting up $label", enabled = !working, modifier = Modifier.testTag("connect.resume.${draft.origin}"), onClick = { accept(draft.origin); autoContinue = true })
                }
                foundForAccount()
                otherWays()
                onCancel?.let { SecondaryButton("Cancel", modifier = Modifier.testTag("connect.cancel"), onClick = it) }
            }
        }
    }
}

@Composable
fun DescriptorSummary(d: DescriptorSummaryModel) {
    val amb = Amb.colors
    Column(
        Modifier.fillMaxWidth().background(amb.accent.copy(alpha = 0.6f), RoundedCornerShape(Amb.radiusControl)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("NStack ${d.towerStatus}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = amb.foreground)
        Text("Protocols: " + d.protocols.joinToString(", "), style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
        Text("Services: " + d.services.joinToString(", "), style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
        Text(
            if (d.advertisesFips) "FIPS uses the selected bundled or shared VPN, with approval for the exact peer host."
            else "Transport: HTTPS with NIP-98 signed requests.",
            style = MaterialTheme.typography.labelSmall, color = if (d.advertisesFips) amb.warning else amb.success,
        )
    }
}

/** What a failed connection attempt says. Network failures arrive without a usable description (raw transport text is never
 * shown), so they get a plain next step; safe connection issues keep their own guidance, and nothing is ever blank. */
internal fun connectionFailureText(e: Throwable): String = when {
    e is studio.otherstuff.ambulando.core.transport.SafeConnectionIssue -> e.connectionIssue.userMessage
    studio.otherstuff.ambulando.core.transport.ConnectionFailure.isTransient(e) -> "Couldn't reach this NStack. Check the address and your connection, then try again."
    e is javax.net.ssl.SSLException -> "Secure connection failed. Check the NStack's certificate."
    else -> e.message?.takeIf { it.isNotBlank() }?.take(240) ?: "The connection could not be confirmed. Try again."
}

/** Explicit tap only: neither a delayed reply nor resuming the activity may launch approval in the background. */
internal fun launchConsentIfResumed(
    lifecycle: androidx.lifecycle.Lifecycle,
    consent: studio.otherstuff.ambulando.app.fips.FipsConsentRequired,
    launch: (android.app.PendingIntent) -> Unit,
): Boolean {
    fun resumed() = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    if (!resumed()) return false
    val intent = consent.takeConsent(::resumed) ?: return false
    // Runs on the UI thread without suspension. Fail closed if a custom handoff changed lifecycle synchronously.
    if (!resumed()) { consent.abandonConsent(); return false }
    launch(intent)
    return true
}

/** Single-shot capture owns its camera only while its Activity is resumed; a result only fills review input. */
internal fun connectionScanOptions() = com.journeyapps.barcodescanner.ScanOptions()
    .setCaptureActivity(ConnectionCaptureActivity::class.java)
    .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
    .setPrompt("Scan your NStack connection QR. Review it in Ambulando before connecting.")
    .setBeepEnabled(false)
    .setBarcodeImageEnabled(false)
    .setOrientationLocked(false)

/** Shared image-import decoder; invoked on IO, also exercised with the independent dashboard PNGs. */
internal fun decodeConnectionQr(bitmap: android.graphics.Bitmap): String {
    require(bitmap.width in 1..2048 && bitmap.height in 1..2048) { "QR image exceeds decode bounds" }
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    val codes = QRCodeMultiReader().decodeMultiple(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))))
    require(codes.size == 1) { "Choose an image containing exactly one connection QR" }
    return codes.single().text.also { require(it.length <= 8192 && it.toByteArray().size <= 8192) { "Connection QR is too large" } }
}
