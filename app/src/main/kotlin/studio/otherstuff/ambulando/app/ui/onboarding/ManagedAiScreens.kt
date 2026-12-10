package studio.otherstuff.ambulando.app.ui.onboarding

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.AppModel
import studio.otherstuff.ambulando.app.BuildConfig
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.EditorialStyle
import studio.otherstuff.ambulando.app.ui.theme.Notice
import studio.otherstuff.ambulando.app.ui.theme.NoticeTone
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.PrimaryButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.theme.ambCard
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.managedai.AdmissionState
import studio.otherstuff.ambulando.core.managedai.ManagedAiController
import studio.otherstuff.ambulando.core.managedai.ManagedAiFailure
import studio.otherstuff.ambulando.core.managedai.TopupState
import studio.otherstuff.ambulando.core.transport.TowerOrigin

/** True when this build names the Ambulando account website; otherwise managed AI credit is not offered. */
val managedAiConfigured: Boolean get() = BuildConfig.ACCOUNT_WEBSITE_ORIGIN.isNotBlank()

/**
 * Managed AI credit (Ambulando ledger): balance, USD 25/50 top-ups and the Cloud plan. Separate from the NStack hosting account.
 * Bring-your-own OpenRouter keys and installed agent CLIs need none of this.
 */
@Composable
fun ManagedAiFlow(model: AppModel, onClose: () -> Unit) {
    val npub = (model.identityState as? IdentityState.Unlocked)?.npub
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(Amb.colors.background).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Managed AI credit", Modifier.weight(1f).padding(start = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp).testTag("managedai.close")) { Text("Close") }
        }
        val website = runCatching { TowerOrigin(BuildConfig.ACCOUNT_WEBSITE_ORIGIN) }.getOrNull()
        if (npub == null || website == null) { Notice(NoticeTone.INFO, if (npub == null) "Unlock your identity first." else "Managed AI credit is not available in this build.", Modifier.padding(16.dp).testTag("managedai.gate")); return@Column }
        ManagedAiScreen(model.onboarding.managedAi(website, npub), launch = model::launchDetached)
    }
}

private fun ManagedAiFailure.userMessage(): String = when (kind) {
    ManagedAiFailure.Kind.NETWORK -> "The account website did not respond. Check your connection and try again."
    ManagedAiFailure.Kind.UNAUTHENTICATED -> "The account website did not accept this identity. Create or sign in to your Ambulando account on the website first."
    ManagedAiFailure.Kind.SUBSCRIPTION_EXISTS -> "You already have a Cloud plan."
    ManagedAiFailure.Kind.LIVE_PAYMENTS_DISABLED -> "Purchases are available in test mode only for now."
    ManagedAiFailure.Kind.UNAVAILABLE -> "Managed AI credit is temporarily unavailable."
    ManagedAiFailure.Kind.INVALID_AMOUNT -> "Top-ups are USD 25 or USD 50."
    else -> "Something went wrong. Try again."
}

@Composable
internal fun ManagedAiScreen(controller: ManagedAiController, launch: (suspend () -> Unit) -> Unit) {
    val s by controller.snapshots.collectAsState()
    val context = LocalContext.current
    fun run(block: suspend () -> Unit) = launch { withContext(Dispatchers.IO) { block() } }
    LaunchedEffect(controller) { withContext(Dispatchers.IO) { controller.load() } }
    // Returning from the payment page asks the website to verify with the provider; the redirect itself counts for nothing.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (s.checkoutUrl != null) run { controller.refresh() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        s.failure?.let { Notice(NoticeTone.ERROR, it.userMessage(), Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("managedai.failure")) }
        val a = s.account
        Column(Modifier.ambCard(Amb.colors).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Your managed AI credit", style = EditorialStyle, color = Amb.colors.foreground, modifier = Modifier.semantics { heading() })
            when {
                a == null -> if (s.busy) CircularProgressIndicator() else Unit
                !a.available -> Text("Managed AI credit is not available yet. Your own OpenRouter key or an installed agent CLI works without it.", style = MaterialTheme.typography.bodyMedium, color = Amb.colors.mutedForeground, modifier = Modifier.testTag("managedai.unavailable"))
                else -> {
                    Text(a.availableCredit!!.display, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("managedai.available"))
                    Text("Monthly included ${a.monthlyIncluded!!.display}${a.monthlyExpiresAt?.let { " · expires ${it.take(10)}" } ?: ""} · Purchased ${a.purchased!!.display} (carries forward)", style = MaterialTheme.typography.bodyMedium, color = Amb.colors.mutedForeground)
                    if (a.openCalls > 0) Text("${a.held!!.display} held for ${a.openCalls} request${if (a.openCalls == 1) "" else "s"} in progress", style = MaterialTheme.typography.bodySmall, color = Amb.colors.mutedForeground)
                    when (a.admission) {
                        AdmissionState.INSUFFICIENT_CREDIT -> Notice(NoticeTone.INFO, "Below USD 0.21: new managed requests are paused until you top up.", Modifier.testTag("managedai.paused"))
                        AdmissionState.DEBT -> Notice(NoticeTone.INFO, "A request used more than your balance (${a.debt!!.display}). Top up to continue.", Modifier.testTag("managedai.debt"))
                        else -> Unit
                    }
                    if (a.testPayments) Text("Test payments", style = MaterialTheme.typography.labelSmall, color = Amb.colors.mutedForeground)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        a.topupOptionsUsdCents.forEach { cents ->
                            OutlinedButton(onClick = { run { controller.startTopup(cents) } }, enabled = !s.busy && s.checkoutUrl == null, modifier = Modifier.heightIn(min = 48.dp).testTag("managedai.topup.$cents")) { Text("Top up USD ${cents / 100}") }
                        }
                    }
                    if (!a.activeSubscription) OutlinedButton(onClick = { run { controller.startCloud() } }, enabled = !s.busy && s.checkoutUrl == null, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("managedai.cloud")) { Text("Start Cloud · USD 50/month") }
                    Text("Cloud includes one hosted workspace, 5 GB storage and USD 50 managed AI credit each paid month. Monthly credit expires at the end of its billing period; top-ups never expire.", style = MaterialTheme.typography.bodySmall, color = Amb.colors.mutedForeground)
                }
            }
        }
        s.checkoutUrl?.let { url ->
            Column(Modifier.ambCard(Amb.colors).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Credit counts only after the payment is confirmed with the provider. Coming back from the payment page does not add it.", style = MaterialTheme.typography.bodyMedium, color = Amb.colors.mutedForeground)
                PrimaryButton("Open payment page", { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)) } }, Modifier.heightIn(min = 48.dp).testTag("managedai.open"))
                OutlinedButton(onClick = { run { controller.refresh() } }, enabled = !s.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("managedai.check")) { Text("Check payment now") }
            }
        }
        s.pendingTopup?.takeIf { it.state == TopupState.CREDITED }?.let { Notice(NoticeTone.INFO, "USD ${it.amountCents / 100} added.", Modifier.testTag("managedai.credited")) }
        s.setup?.let { setup ->
            Notice(NoticeTone.INFO, when {
                setup.state == "ready" -> "Your Cloud plan is ready."
                setup.creditReady && setup.workspaceState == "blocked" -> "Payment confirmed and managed AI credit added. Hosted workspace provisioning is not available yet; it will finish when it is."
                else -> "Payment received. Finishing setup…"
            }, Modifier.testTag("managedai.setup"))
        }
    }
}
