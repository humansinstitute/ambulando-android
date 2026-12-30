package studio.otherstuff.ambulando.app.browser

import studio.otherstuff.ambulando.app.ui.theme.GeistMono
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import studio.otherstuff.ambulando.app.ui.onboarding.PassageMark
import studio.otherstuff.ambulando.app.ui.onboarding.shortNpub
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.Notice
import studio.otherstuff.ambulando.app.ui.theme.NoticeTone
import studio.otherstuff.ambulando.app.ui.theme.PrimaryButton
import studio.otherstuff.ambulando.core.browser.BrowserURLPolicy
import studio.otherstuff.ambulando.core.browser.NIP07Decision
import studio.otherstuff.ambulando.core.browser.NIP07Prompt
import java.net.URI
import java.text.DateFormat
import java.util.Date

/**
 * The browser over the app: the selected tab's page and one compact bottom bar — Ambulando (back to exactly where
 * the user was), back, forward, the address with a lock, the tab count and a ••• menu.
 */
@Composable
fun BrowserScreen(browser: BrowserModel) {
    BrowserFileFlows(browser)
    val amb = Amb.colors
    val context = LocalContext.current
    val tab = browser.selected
    BackHandler(enabled = browser.presented) {
        if (tab != null && tab.canGoBack) browser.back(tab) else browser.hide()
    }
    Column(Modifier.fillMaxSize().background(amb.background).statusBarsPadding().testTag("browser")) {
        tab?.site?.let { site ->
            val scope = remember(site) { site.approvalScope }
            val saved = browser.operationGrants.filter { it.scope == scope }
            val minutes by androidx.compose.runtime.produceState(0L, scope, browser.approvalEpoch) {
                while (true) {
                    val left = browser.remaining(scope)
                    value = (left + 59_999) / 60_000
                    if (left == 0L) break
                    kotlinx.coroutines.delay(minOf(left, 1000L))
                }
            }
            val retry = remember(scope, browser.approvalEpoch) { browser.revocationPending(scope) }
            if (retry || minutes > 0 || saved.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    val status = listOfNotNull(
                        if (minutes > 0) "All key requests · " + when {
                            minutes <= 60 -> "$minutes min"
                            minutes < 1440 -> "${minutes / 60} h ${minutes % 60} min"
                            else -> "${minutes / 1440} d ${minutes / 60 % 24} h ${minutes % 60} min"
                        } else null,
                        if (saved.isNotEmpty()) "Remembered " + saved.joinToString(limit = 3) { it.operation } else null
                    ).joinToString(" · ")
                    Text(if (retry) "Revoked in memory. Could not save. Retry before restarting." else status, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    TextButton(onClick = { browser.revokeInstallation(scope) }, modifier = Modifier.testTag("nostr.revoke")) {
                        Text(if (retry) "Retry revoke" else "Revoke all")
                    }
                }
            }
        }
        val unavailable = browser.unavailable
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                unavailable != null && tab == null -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Notice(NoticeTone.WARNING, unavailable, Modifier.testTag("browser.unavailable"))
                }
                tab == null || tab.isBlank && !tab.loading -> BrowserStartPage(browser)
                else -> key(tab.id) {
                    AndroidView(
                        // Chromium needs a window for native controls such as <select>.
                        // Tabs outlive the Activity, so lend them its context only while hosted.
                        factory = { host ->
                            (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
                            (tab.webView.context as android.content.MutableContextWrapper).baseContext = host
                            tab.webView
                        },
                        onRelease = { view ->
                            (view.context as android.content.MutableContextWrapper).baseContext = view.context.applicationContext
                        },
                        modifier = Modifier.fillMaxSize().testTag("browser.page"),
                    )
                }
            }
            tab?.refusal?.let { Notice(NoticeTone.WARNING, it, Modifier.align(Alignment.TopCenter).padding(8.dp).testTag("browser.refusal")) }
            if (tab != null && tab.loading) LinearProgressIndicator(progress = { tab.progress }, modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter))
        }
        browser.fileTransfer?.let { transfer ->
            Column(Modifier.fillMaxWidth().testTag("browser.download.progress")) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Saving ${transfer.request.filename} · ${transfer.received / 1024} KB", modifier = Modifier.weight(1f), maxLines = 1)
                    TextButton(onClick = { transfer.cancel() }, modifier = Modifier.testTag("browser.download.cancel")) { Text("Cancel") }
                }
                if (transfer.total > 0) LinearProgressIndicator(progress = { (transfer.received.toFloat() / transfer.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        BottomBar(browser, tab)
    }
    if (browser.showingTabs) TabsSheet(browser)
    browser.prompt?.let { prompt -> androidx.compose.runtime.key(prompt.id) { NostrApprovalSheet(prompt) { browser.answer(prompt, it) } } }
    browser.pendingExternal?.let { request ->
        val url = request.url
        val scheme = url.substringBefore(':')
        AlertDialog(
            onDismissRequest = { browser.pendingExternal = null },
            title = { Text("Open in another app?") },
            text = { Text(url, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(onClick = {
                    val current = browser.pendingExternal === request && request.current && browser.selected === request.tab && browser.presented
                    browser.pendingExternal = null
                    if (current) try { context.startActivity(BrowserExternal.intent(url)) } catch (_: ActivityNotFoundException) { browser.selected?.refusal = "No app on this device opens $scheme: links." } catch (_: Exception) { browser.selected?.refusal = "This external signer link is not supported safely." }
                }) { Text("Open $scheme:") }
            },
            dismissButton = { TextButton(onClick = { browser.pendingExternal = null }) { Text("Cancel") } },
        )
    }
    BrowserPermissionFlow(browser)
    BrowserFullscreenFlow(browser)
    browser.dialog?.let { d ->
        var value by remember(d) { mutableStateOf(d.defaultValue.orEmpty()) }
        AlertDialog(
            onDismissRequest = { d.reply(false); browser.dialog = null },
            title = { Text(d.origin) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(d.message); if (d.defaultValue != null) TextField(value = value, onValueChange = { value = it }, modifier = Modifier.testTag("browser.dialog.input")) } },
            confirmButton = { TextButton(onClick = { d.reply(true, value); browser.dialog = null }) { Text("OK") } },
            dismissButton = if (d.confirm) ({ TextButton(onClick = { d.reply(false); browser.dialog = null }) { Text("Cancel") } }) else null,
        )
    }
}

@Composable
private fun key(id: Any, content: @Composable () -> Unit) = androidx.compose.runtime.key(id) { content() }

@Composable
private fun BottomBar(browser: BrowserModel, tab: BrowserTab?) {
    val amb = Amb.colors
    val context = LocalContext.current
    var editing by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(amb.card).navigationBarsPadding().imePadding()) {
        HorizontalDivider(thickness = 0.5.dp, color = amb.border)
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (editing) {
                TextField(
                    value = address, onValueChange = { address = it }, singleLine = true,
                    placeholder = { Text("Search or enter address") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onGo = {
                        val target = tab ?: run { browser.open(null); browser.selected }
                        if (target != null && browser.go(address, target)) editing = false
                    }),
                    colors = TextFieldDefaults.colors(focusedContainerColor = amb.muted, unfocusedContainerColor = amb.muted),
                    modifier = Modifier.weight(1f).testTag("browser.address"),
                )
                TextButton(onClick = { editing = false }) { Text("Cancel") }
            } else {
                IconButton(onClick = { browser.hide() }, modifier = Modifier.semantics { contentDescription = "Back to Ambulando" }.testTag("browser.ambulando")) { PassageMark(22.dp) }
                IconButton(onClick = { tab?.let { browser.back(it) } }, enabled = tab?.canGoBack == true) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
                if (tab?.canGoForward == true) {
                    IconButton(onClick = { browser.forward(tab) }) { Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Forward") }
                }
                Row(
                    Modifier.weight(1f).heightIn(min = 36.dp).background(amb.muted, RoundedCornerShape(10.dp))
                        .clickable { address = tab?.url?.takeUnless { tab.isBlank }.orEmpty(); editing = true }
                        .padding(horizontal = 10.dp).testTag("browser.addressLabel"),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (tab?.origin != null) Icon(Icons.Outlined.Lock, contentDescription = "Secure", tint = amb.secondaryForeground, modifier = Modifier.size(14.dp))
                    Text(
                        tab?.url?.takeUnless { tab.isBlank }?.let { BrowserURLPolicy.navigationAddress(it)?.host ?: it.takeIf { value -> value == "about:blank" } } ?: "Search or enter address",
                        style = MaterialTheme.typography.bodyMedium, color = if (tab?.isBlank != false) amb.secondaryForeground else amb.foreground,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (tab != null && !tab.isBlank && tab.site == null) {
                    IconButton(onClick = { browser.reload(tab) }, modifier = Modifier.testTag("browser.refresh")) {
                        Icon(Icons.Outlined.Refresh, "Refresh page")
                    }
                }
                Box(
                    Modifier.padding(horizontal = 6.dp).size(28.dp).border(1.5.dp, amb.foreground, RoundedCornerShape(6.dp))
                        .clickable { browser.showingTabs = true }
                        .semantics { contentDescription = "${browser.tabs.size} open ${if (browser.tabs.size == 1) "tab" else "tabs"}" }
                        .testTag("browser.tabs"),
                    contentAlignment = Alignment.Center,
                ) { Text("${browser.tabs.size}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold) }
                Box {
                    IconButton(onClick = { menu = true }, modifier = Modifier.testTag("browser.menu")) { Icon(Icons.Outlined.MoreHoriz, "Browser menu") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (tab != null) {
                            if (tab.loading) DropdownMenuItem(text = { Text("Stop loading") }, leadingIcon = { Icon(Icons.Outlined.Close, null) }, onClick = { menu = false; tab.webView.stopLoading() })
                            else if (!tab.isBlank && tab.site == null) DropdownMenuItem(text = { Text("Reload") }, leadingIcon = { Icon(Icons.Outlined.Refresh, null) }, onClick = { menu = false; browser.reload(tab) })
                            val url = tab.url
                            if (tab.site == null && url != null && url.startsWith("https://")) {
                                DropdownMenuItem(text = { Text("Share") }, leadingIcon = { Icon(Icons.Outlined.Share, null) }, onClick = {
                                    menu = false
                                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null))
                                })
                                DropdownMenuItem(text = { Text("Open in browser") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) }, onClick = {
                                    menu = false
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                                })
                            }
                            if (browser.canSaveFavourite(tab)) {
                                val saved = browser.favourite(tab) != null
                                DropdownMenuItem(text = { Text(if (saved) "Remove from favourites" else "Add to favourites") },
                                    leadingIcon = { Icon(if (saved) Icons.Filled.Star else Icons.Outlined.StarOutline, null) },
                                    onClick = { menu = false; browser.toggleFavourite(tab) }, modifier = Modifier.testTag("browser.menu.favourite"))
                            }
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("New tab") }, leadingIcon = { Icon(Icons.Outlined.Add, null) }, onClick = { menu = false; browser.open(null) })
                            DropdownMenuItem(text = { Text("Close tab") }, leadingIcon = { Icon(Icons.Outlined.Close, null) }, onClick = { menu = false; browser.close(tab) })
                            DropdownMenuItem(text = { Text("Revoke page camera, microphone and location") }, onClick = { menu = false; browser.revokePagePermissions(tab) })
                            val origin = tab.origin
                            if (tab.site == null && origin != null && (browser.sites[origin] != null || browser.operationGrants.any { it.origin == origin && it.scope == null })) {
                                HorizontalDivider()
                                browser.operationGrants.filter { it.origin == origin && it.scope == null }.sortedBy { it.operation }.forEach { grant ->
                                    val label = when (grant.operation) {
                                        "encrypt" -> "encryption"
                                        "decrypt" -> "decryption"
                                        else -> "signing kind ${grant.operation.removePrefix("sign:")}"
                                    }
                                    DropdownMenuItem(text = { Text("Revoke $label for this site") }, onClick = { menu = false; browser.revoke(grant) })
                                }
                                DropdownMenuItem(text = { Text("Revoke all Nostr permissions for ${runCatching { URI(origin).host }.getOrNull() ?: origin}") },
                                    leadingIcon = { Icon(Icons.Outlined.Key, null) }, onClick = { menu = false; browser.forget(origin) })
                            }
                        } else {
                            DropdownMenuItem(text = { Text("New tab") }, leadingIcon = { Icon(Icons.Outlined.Add, null) }, onClick = { menu = false; browser.open(null) })
                        }
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text("Clear browsing data", color = Amb.colors.destructive) }, leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null, tint = Amb.colors.destructive) },
                            onClick = { menu = false; browser.clearBrowsingData() })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabsSheet(browser: BrowserModel) {
    val amb = Amb.colors
    ModalBottomSheet(onDismissRequest = { browser.showingTabs = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().clickable { browser.showingTabs = false; browser.hide() }.padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PassageMark(22.dp); Text("Ambulando", fontWeight = FontWeight.SemiBold)
            }
            HorizontalDivider()
            Text("Tabs", style = MaterialTheme.typography.labelLarge, color = amb.mutedForeground, modifier = Modifier.padding(vertical = 8.dp))
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(browser.tabs.toList(), key = { it.id }) { tab ->
                    Row(
                        Modifier.fillMaxWidth().background(if (tab.id == browser.selected?.id) amb.muted else amb.card, RoundedCornerShape(Amb.radiusControl))
                            .clickable { browser.select(tab) }.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(tab.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                            tab.url?.takeUnless { tab.isBlank }?.let { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground) }
                        }
                        IconButton(onClick = { browser.close(tab) }) { Icon(Icons.Outlined.Close, "Close ${tab.displayTitle}") }
                    }
                }
            }
            OutlinedButton(onClick = { browser.showingTabs = false; browser.open(null) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("New tab") }
        }
    }
}

/** The native question for `window.nostr`: which site is asking and, for a signature, exactly what is signed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NostrApprovalSheet(prompt: NIP07Prompt, decide: (NIP07Decision) -> Unit) {
    val amb = Amb.colors
    val connect = prompt.kind is NIP07Prompt.Kind.Connect
    val cipher = prompt.kind as? NIP07Prompt.Kind.Cipher
    val action = if (cipher?.decrypt == true) "Decrypt" else "Encrypt"
    val host = runCatching { URI(prompt.context.origin).host }.getOrNull() ?: prompt.context.origin
    ModalBottomSheet(
        onDismissRequest = { decide(NIP07Decision.Deny(remember = false)) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("nostr.sheet"),
    ) {
        val kind = prompt.kind
        val needsReview = kind is NIP07Prompt.Kind.Sign && prompt.context.installation != null
        val details = if (kind is NIP07Prompt.Kind.Sign && needsReview) {
            val event = kind.event
            val lines by androidx.compose.runtime.produceState<Pair<List<String>, List<String>>?>(null, event) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val content = reviewChunks(event.content.ifEmpty { "No content" })
                    content to buildList {
                        event.tags.forEach { tag ->
                            addAll(reviewChunks(kotlinx.serialization.json.JsonArray(tag.map {
                                kotlinx.serialization.json.JsonPrimitive(it)
                            }).toString()))
                        }
                    }
                }
            }
            lines
        } else null
        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (connect) "Connect to Nostr" else if (cipher != null) "$action with NIP-44" else "Sign with Nostr", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Row(
                Modifier.fillMaxWidth().background(amb.muted, RoundedCornerShape(Amb.radiusControl)).padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Outlined.Lock, null, tint = amb.foreground, modifier = Modifier.size(20.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(host, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("nostr.origin"))
                    Text(prompt.context.origin, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = GeistMono), color = amb.secondaryForeground)
                }
            }
            Text(
                if (connect) "This site wants to see your Nostr public key. Signing, encryption and decryption have separate permissions."
                else if (cipher != null) "This site wants to ${action.lowercase()} a message using your active Nostr account. Encryption and decryption have separate permissions."
                else "This site wants your signature on the event below.",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (kind is NIP07Prompt.Kind.Sign) {
                val event = kind.event
                Text("What will be signed", style = MaterialTheme.typography.labelLarge, color = amb.mutedForeground)
                Labeled("Kind", "${event.kind} · ${kindName(event.kind)}")
                Labeled("Time", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(event.createdAt * 1000)))
                if (prompt.context.installation != null) {
                    if (details == null) {
                        Text("Preparing event…")
                        return@Column
                    }
                    androidx.compose.runtime.key(prompt.id) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).testTag("nostr.content")) {
                            val (content, tags) = details
                            item {
                                Text("Content", style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.padding(bottom = 6.dp))
                            }
                            items(content) { chunk ->
                                Text(chunk, style = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono),
                                    modifier = Modifier.fillMaxWidth().background(amb.muted).padding(10.dp))
                            }
                            item {
                                Text("Tags (${event.tags.size})", style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.padding(top = 16.dp, bottom = 6.dp))
                            }
                            items(tags) { chunk ->
                                Text(chunk, style = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono))
                            }
                        }
                    }
                } else {
                    if (event.content.isEmpty()) Text("No content", color = amb.mutedForeground)
                    else Text(event.content.take(4000), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = GeistMono),
                        modifier = Modifier.fillMaxWidth().background(amb.muted, RoundedCornerShape(Amb.radiusControl)).padding(8.dp).testTag("nostr.content"))
                    if (event.content.length > 4000) Text("Showing the first 4,000 characters")
                    event.tags.take(20).forEach { tag ->
                        Text(tag.joinToString(" · "), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = GeistMono), maxLines = 4, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (prompt.context.installation == null && event.tags.size > 20) Text("and ${event.tags.size - 20} more", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
            }
            if (prompt.installedPeer) Text("This request uses another account’s key. Approval applies only to this request.")
            if (cipher != null) Labeled("Peer key", cipher.peer)
            prompt.npub?.let { Labeled("Your key", shortNpub(it)) }
            if (prompt.context.installation == null) Text(if (connect) "Allow once shares your public key for this request. Allow until revoked remembers this exact site and account. Revoke in the browser menu."
                else "Allow until revoked remembers only ${if (cipher != null) (if (cipher.decrypt) "decryption" else "encryption") else "signing kind ${(kind as NIP07Prompt.Kind.Sign).event.kind}"} for this exact site and account. Revoke it in the browser menu.",
                style = MaterialTheme.typography.bodyMedium, color = amb.secondaryForeground)
            if (prompt.context.installation != null && prompt.context.scope != null && !prompt.installedPeer) {
                val type = when (kind) {
                    NIP07Prompt.Kind.Connect -> "public key access"
                    is NIP07Prompt.Kind.Sign -> "signing kind ${kind.event.kind}"
                    is NIP07Prompt.Kind.Cipher -> "self-${if (kind.decrypt) "decryption" else "encryption"}"
                }
                if (kind is NIP07Prompt.Kind.Sign && kind.event.kind == 27235) {
                    Text("This signing type can authorize reads and writes at every approved destination.",
                        style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                }
                val durationText = if (prompt.context.authorVerified)
                    "This approval continues across updates by the same author with unchanged app permissions."
                else "This approval applies only to this version."
                Text("For this installation, account and workspace. $durationText Remembering covers every $type request until revoked. " +
                    "Allowing all key requests includes your public key, signing any event kind, and encrypting or decrypting your own data. " +
                    "The app can act as you and send data to its approved destinations. No extra file or network access. " +
                    "The timer ends early on lock or restart. Revoke above the app.",
                    style = MaterialTheme.typography.bodySmall)
                for (window in NIP07Decision.Window.entries) {
                    val duration = when (window) {
                        NIP07Decision.Window.HOUR -> "60 minutes"
                        NIP07Decision.Window.DAY -> "24 hours"
                        NIP07Decision.Window.WEEK -> "1 week"
                    }
                    OutlinedButton(
                        onClick = { decide(NIP07Decision.Allow(false, window)) },
                        modifier = Modifier.fillMaxWidth().testTag("nostr.${window.name.lowercase()}")
                    ) { Text("Allow all key requests for this app · $duration") }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            HorizontalDivider()
            if (prompt.context.authorVerified && !prompt.installedPeer) {
                Text("Until revoked includes same-author updates with unchanged permissions.", style = MaterialTheme.typography.labelSmall)
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val ready = !needsReview || details != null
                OutlinedButton( onClick = { decide(NIP07Decision.Allow(false)) },
                    enabled = ready, modifier = Modifier.weight(1f).fillMaxHeight().testTag("nostr.allow")) {
                    Text("Allow once", textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
                val installed = prompt.context.installation != null
                if (!installed || (prompt.context.scope != null && !prompt.installedPeer)) {
                    OutlinedButton(onClick = { decide(NIP07Decision.Allow(true)) }, enabled = ready,
                        modifier = Modifier.weight(1f).fillMaxHeight().testTag(if (installed) "nostr.type" else "nostr.always")) {
                        Text("Allow until revoked", textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            }
            OutlinedButton(destructive = true, onClick = { decide(NIP07Decision.Deny(false)) }, modifier = Modifier.fillMaxWidth().testTag("nostr.deny")) { Text("Deny", fontWeight = FontWeight.SemiBold) }

        }
    }
}

@Composable
private fun Labeled(label: String, value: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = Amb.colors.secondaryForeground)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.testTag("nostr.remember"))
    }
}

fun kindName(kind: Int): String = when (kind) {
    0 -> "Profile"
    1 -> "Note"
    3 -> "Follow list"
    4 -> "Direct message (NIP-04)"
    5 -> "Deletion"
    6 -> "Repost"
    7 -> "Reaction"
    1111 -> "Comment"
    9734 -> "Zap request"
    10002 -> "Relay list"
    22242 -> "Relay sign-in (NIP-42)"
    24242 -> "Blossom authorisation"
    27235 -> "HTTP sign-in (NIP-98)"
    30023 -> "Article"
    else -> "Other"
}

internal fun reviewChunks(value: String): List<String> = buildList {
    var start = 0
    while (start < value.length) {
        var end = minOf(start + 1024,value.length)
        if (end < value.length && value[end - 1].isHighSurrogate()) end--
        add(value.substring(start,end))
        start = end
    }
}
