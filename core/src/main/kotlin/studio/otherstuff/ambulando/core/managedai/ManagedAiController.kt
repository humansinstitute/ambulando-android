package studio.otherstuff.ambulando.core.managedai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.onboarding.BoundSigner
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin

/**
 * Managed AI credit for one (website origin, unlocked identity). All payment state is held by the website and the ledger, so a
 * relaunch resumes from the server: the account view lists open top-ups and the Cloud start returns the person's open setup.
 * Credit is shown only from the ledger projection after the server has verified the provider payment.
 */
class ManagedAiController(private val api: ManagedAiAPI) {
    companion object {
        /** Signs only as [npub], refusing a vault that switched identity, as the onboarding controllers do. */
        fun create(website: TowerOrigin, npub: String, signer: EventSigner, requireSigner: suspend (String) -> Unit, transport: HttpTransport) =
            ManagedAiController(ManagedAiAPI(TowerClient(website, transport, BoundSigner(signer, npub, NostrKeys.publicKeyHex(npub) ?: "", requireSigner))))
    }

    data class Snapshot(
        val account: ManagedAiAccount? = null,
        val checkoutUrl: String? = null,
        val pendingTopup: ManagedAiTopup? = null,
        val setup: CloudSetup? = null,
        val busy: Boolean = false,
        val failure: ManagedAiFailure? = null,
    ) {
        /** New managed requests are paused (below USD 0.21 or owed); BYO providers are unaffected. */
        val paused: Boolean get() = account?.available == true && account.admission != AdmissionState.OK
    }

    private val state = MutableStateFlow(Snapshot())
    val snapshots: StateFlow<Snapshot> = state.asStateFlow()
    private val lock = Mutex()
    private var topupId: String? = null
    private var setupId: String? = null

    fun snapshot(): Snapshot = state.value

    private suspend fun step(block: suspend () -> Unit) = lock.withLock {
        state.value = state.value.copy(busy = true, failure = null)
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: ManagedAiFailure) { state.value = state.value.copy(failure = e) }
        catch (e: Exception) { state.value = state.value.copy(failure = ManagedAiFailure(ManagedAiFailure.Kind.NETWORK)) }
        finally { state.value = state.value.copy(busy = false) }
    }

    suspend fun load() = step { state.value = state.value.copy(account = api.account()) }

    suspend fun startTopup(amountCents: Int) = step {
        val c = api.startTopup(amountCents)
        topupId = c.id
        state.value = state.value.copy(checkoutUrl = c.checkoutUrl, pendingTopup = ManagedAiTopup(c.id, amountCents, TopupState.CHECKOUT_OPEN))
    }

    suspend fun startCloud() = step {
        val c = api.startCloud()
        setupId = c.id
        state.value = state.value.copy(checkoutUrl = c.checkoutUrl)
    }

    /** After returning from the payment page (or on demand): asks the server to verify, then rereads the ledger. */
    suspend fun refresh() = step {
        topupId?.let { id ->
            val t = api.topup(id)
            state.value = state.value.copy(pendingTopup = t)
            if (t.state == TopupState.CREDITED || t.state == TopupState.EXPIRED) { topupId = null; state.value = state.value.copy(checkoutUrl = null) }
        }
        setupId?.let { id ->
            val s = api.setup(id)
            state.value = state.value.copy(setup = s)
            if (s.settled) { setupId = null; state.value = state.value.copy(checkoutUrl = null) }
        }
        state.value = state.value.copy(account = api.account())
    }
}
