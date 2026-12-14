package studio.otherstuff.ambulando.app

import java.io.File
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.app.security.KeystoreBox
import studio.otherstuff.ambulando.app.security.SealedFile
import studio.otherstuff.ambulando.core.crypto.IdentityError
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.e1.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import studio.otherstuff.ambulando.core.workspaces.WorkspaceCatalog

// Reused Flight Deck PG app namespace fallback for a brand-new actor with zero prior listings before invite redeem.
// Never hardcodes a host; authoritative app_npub still comes from the server's workspace listing whenever present.
internal const val FLIGHT_DECK_PG_APP_NPUB = "npub1dkpn5rdxj54ns7jnml8yqrhwu43z6q8qmazr66zl0s0c9jz3638s9ujwwg"

/** Per-boundary Keystore-sealed vault for verified E1 governance policy and epoch keys. */
internal fun AppModel.e1VaultFor(boundary: WorkspaceBoundary): E1Vault {
    dependencies?.e1Vault?.let { return it(boundary) }
    val dir = File(environment.baseDir, "E1/v2")
    val file = File(dir, "${boundary.id}.sealed")
    val alias = "ambulando.testfork.e1.v2.${boundary.id}"
    val aad = "ambulando.testfork.e1.v2|${boundary.id}"
    return object : E1Vault {
        private val sealed by lazy { SealedFile(file, KeystoreBox(alias, true), aad) }
        override fun read(): ByteArray? = sealed.read()
        override fun write(bytes: ByteArray) = sealed.write(bytes)
        override fun delete() {
            file.delete()
            runCatching { KeystoreBox(alias, true).destroy() }
        }
    }
}

/**
 * Provides an [E1WorkspaceSession] ONLY for encrypted workspaces in the Test Fork build.
 * Ordinary workspaces (and the normal production build) receive `null` and run completely unchanged.
 */
internal suspend fun AppModel.e1WorkspaceSession(
    connection: ConnectionRecord,
    workspace: WorkspaceRecord,
    store: LocalStore,
): E1WorkspaceSession? {
    if (!BuildConfig.TEST_FORK || environment.isSample) return null
    val boundary = WorkspaceBoundary.of(connection, workspace)
    val vault = e1VaultFor(boundary)
    val hasVault = runCatching { vault.read()?.also { it.fill(0) } != null }.getOrDefault(false)
    val encrypted = hasVault || E1WorkspaceMode.isExpected(catalog, boundary) || E1WorkspaceMode.advertisesE1(workspace)
    if (!encrypted) return null
    E1WorkspaceMode.markExpected(catalog, boundary)
    store.prepareEncryptedProjection(boundary.workspaceId)
    return E1WorkspaceSession(boundary, identity, vault, transport)
}

/** Returns any already-pinned policy event id for `(origin, signer, workspaceId)` across known app namespaces. */
private suspend fun AppModel.existingPinnedPolicyId(
    originUrl: String,
    signerNpub: String,
    workspaceId: String,
    candidateApps: Collection<String>,
): String? {
    val apps = linkedSetOf<String>().apply {
        addAll(candidateApps)
        add(FLIGHT_DECK_PG_APP_NPUB)
        for (c in catalog.reader.connections().filter { it.origin == originUrl && it.signerNpub == signerNpub }) {
            for (w in catalog.reader.workspaces(c.id).filter { it.id == workspaceId }) add(w.appNpub)
        }
    }
    for (app in apps) {
        val boundary = WorkspaceBoundary(originUrl, signerNpub, app, workspaceId)
        val vault = e1VaultFor(boundary)
        if (runCatching { vault.read()?.also { it.fill(0) } != null }.getOrDefault(false)) {
            val policyId = try {
                E1WorkspaceSession(boundary, identity, vault, transport).use { it.pinnedPolicyId() }
            } catch (_: Exception) {
                // An unreadable/corrupted existing vault must still fail closed and never be overwritten by an invite.
                "existing-pinned-vault"
            }
            if (policyId != null) return policyId
        }
    }
    return null
}

/**
 * Redeems a named or open-code prewrapped v2 E1 invitation against the invitation's verified HTTPS origin
 * (no hardcoded host), prevents rollback against any existing pinned policy head, verifies anchor/policy/epochs/grants,
 * installs verified keys into the boundary's sealed vault, and registers the workspace in the ordinary catalog/runtime.
 */
internal suspend fun AppModel.joinEncryptedInvite(input: String, explicitOrigin: String? = null) {
    check(BuildConfig.TEST_FORK) { "Encrypted invitations are only enabled in the Test Fork build." }
    val signer = (identity.state() as? IdentityState.Unlocked)?.npub ?: throw IdentityError.Locked
    val actorHex = NostrKeys.publicKeyHex(signer) ?: throw IdentityError.Locked
    E1Invite.parse(input, explicitOrigin).use { invite ->
        val origin = TowerOrigin(invite.origin)
        val descriptor = catalogSync.checkDescriptor(origin)
        val client = TowerClient(origin, transport, identity)
        val api = TowerAPI(client)

        val priorListing = runCatching { api.workspaces() }.getOrDefault(emptyList())
        val priorMatch = priorListing.firstOrNull { it.id == invite.workspace }
        val appHint = priorMatch?.appNpub ?: priorListing.firstOrNull()?.appNpub ?: FLIGHT_DECK_PG_APP_NPUB

        // Rollback prevention: refuse to redeem or replace any already-pinned policy head for this workspace.
        val existingHead = existingPinnedPolicyId(origin.url, signer, invite.workspace, listOfNotNull(priorMatch?.appNpub, appHint))
        if (existingHead != null) {
            throw IllegalStateException("This encrypted workspace is already joined on this device; a new invitation cannot replace the pinned policy head.")
        }

        val now = System.currentTimeMillis() / 1000
        val redeemBytes = invite.redeem(client, actorHex, appHint, now)
        val responseJson = Json.parseToJsonElement(redeemBytes.decodeToString()).jsonObject

        // Verify join with explicit priorHead check (fail closed if anything changed concurrently).
        val concurrentHead = existingPinnedPolicyId(origin.url, signer, invite.workspace, listOfNotNull(priorMatch?.appNpub, appHint))
        val joined = invite.verifyJoin(responseJson, actorHex, now, priorHead = concurrentHead, identity = identity)
        try {
            val postListing = runCatching { api.workspaces() }.getOrDefault(priorListing)
            val listedWorkspace = postListing.firstOrNull { it.id == invite.workspace }
                ?: priorMatch
                ?: WorkspaceRecord.parse(buildJsonObject {
                    put("identity", buildJsonObject {
                        put("workspace_id", invite.workspace)
                        put("app_npub", appHint)
                    })
                    put("label", "Encrypted workspace")
                    put("e1", buildJsonObject { put("mode", "encrypted_active") })
                })
            val encryptedRecord = if (E1WorkspaceMode.advertisesE1(listedWorkspace)) listedWorkspace else {
                WorkspaceRecord.parse(JsonObject(listedWorkspace.raw + ("e1" to buildJsonObject { put("mode", "encrypted_active") })))
            }

            if (!environment.isSample) WorkspaceCatalog.prepareExplicitConnection(catalog)
            val existingConn = catalog.reader.connections().firstOrNull { it.origin == origin.url && it.signerNpub == signer }
            val connection = existingConn ?: catalog.writer.saveConnection(ConnectionRecord.create(origin, signer, descriptor.stack?.towerNpub))
            val boundary = WorkspaceBoundary.of(connection, encryptedRecord)

            // Final rollback check against the authoritative boundary before persisting keys.
            val vault = e1VaultFor(boundary)
            if (vault.read()?.also { it.fill(0) } != null) {
                throw IllegalStateException("This encrypted workspace is already joined on this device; a new invitation cannot replace the pinned policy head.")
            }
            E1WorkspaceSession(boundary, identity, vault, transport).use { session ->
                session.install(joined)
            }
            E1WorkspaceMode.markExpected(catalog, boundary)

            val mergedWorkspaces = (catalog.reader.workspaces(connection.id) + postListing)
                .filterNot { it.id == encryptedRecord.id && it.appNpub == encryptedRecord.appNpub }
                .distinctBy { it.id to it.appNpub } + encryptedRecord
            catalog.writer.replaceWorkspaces(connection.id, mergedWorkspaces)
            runtimes.invalidateApplication(boundary)
            openJoinedEncryptedBoundary(connection, encryptedRecord)
        } catch (e: Throwable) {
            joined.close()
            throw e
        }
    }
}

/**
 * Migrates build-165 `E1Pilot` keys (`E1/<actor>/workspace.sealed`) and pending encrypted edits into the
 * ordinary per-boundary vault and SQLite partition. Discovers `(origin, appNpub)` dynamically from 165's
 * persisted `e1.selected:<npub>:<origin>:<app>` catalog key or existing catalog entries — zero hardcoded host.
 */
internal suspend fun AppModel.migrateLegacy165E1(signerNpub: String) {
    if (!BuildConfig.TEST_FORK || environment.isSample) return
    val actorHex = NostrKeys.publicKeyHex(signerNpub) ?: return
    val legacyDir = File(environment.baseDir, "E1/$actorHex")
    val legacyVaultFile = File(legacyDir, "workspace.sealed")
    if (!legacyVaultFile.isFile) return

    val candidates = linkedSetOf<Pair<String, String>>()
    val prefix = "e1.selected:$signerNpub:"
    for ((key, _) in catalog.reader.statesWithPrefix(prefix)) {
        val rest = key.removePrefix(prefix)
        val idx = rest.lastIndexOf(":npub1")
        if (idx > 0) {
            val origin = rest.substring(0, idx)
            val app = rest.substring(idx + 1)
            if (NostrKeys.isValidNpub(app)) candidates.add(origin to app)
        }
    }
    for (c in catalog.reader.connections().filter { it.signerNpub == signerNpub }) {
        for (w in catalog.reader.workspaces(c.id)) {
            candidates.add(c.origin to w.appNpub)
        }
        candidates.add(c.origin to FLIGHT_DECK_PG_APP_NPUB)
    }
    if (candidates.isEmpty()) return

    val legacyAlias = "ambulando.testfork.e1.$actorHex"
    val legacyReader = dependencies?.legacy165VaultReader ?: { file, aad ->
        SealedFile(file, KeystoreBox(legacyAlias, true), aad).read()
    }
    for ((originStr, appNpub) in candidates) {
        val plaintext = runCatching {
            legacyReader(legacyVaultFile, "$legacyAlias|$originStr|$appNpub")
        }.getOrNull() ?: continue
        val migrated = try {
            E1LegacyUpgrade.parseLegacyVault(plaintext, actorHex, legacyDir)
        } finally {
            plaintext.fill(0)
        }
        try {
            val origin = TowerOrigin(migrated.origin)
            val connection = catalog.reader.connections().firstOrNull { it.origin == origin.url && it.signerNpub == signerNpub }
                ?: catalog.writer.saveConnection(ConnectionRecord.create(origin, signerNpub, null))
            val existingWs = catalog.reader.workspaces(connection.id)
                .firstOrNull { it.id == migrated.workspaceId && it.appNpub == migrated.appNpub }
            val ws = existingWs ?: WorkspaceRecord.parse(buildJsonObject {
                put("identity", buildJsonObject {
                    put("workspace_id", migrated.workspaceId)
                    put("app_npub", migrated.appNpub)
                })
                put("label", "Encrypted workspace")
                put("e1", buildJsonObject { put("mode", "encrypted_active") })
            })
            if (existingWs == null) {
                catalog.writer.replaceWorkspaces(connection.id, catalog.reader.workspaces(connection.id) + ws)
            }
            val boundary = WorkspaceBoundary.of(connection, ws)
            // Import any pending 165 offline encrypted edits into the ordinary SQLite partition BEFORE session.close() zeroizes keys!
            val partition = openPartitionForMigration(connection, ws)
            if (partition != null) {
                E1LegacyUpgrade.importPendingEdits(migrated.legacyOutboxDir, connection, boundary, actorHex, migrated.keys, partition)
            }

            val newVault = e1VaultFor(boundary)
            E1WorkspaceSession(boundary, identity, newVault, transport).use { session ->
                if (!session.load()) session.install(migrated.keys)
            }
            E1WorkspaceMode.markExpected(catalog, boundary)

            // Ensure the migrated workspace is enabled in ordinary WorkspacePreferences.
            val prefs = WorkspaceCatalog.preferences(catalog) ?: studio.otherstuff.ambulando.core.workspaces.WorkspacePreferences()
            if (boundary.id !in prefs.enabled) {
                WorkspaceCatalog.save(catalog, prefs.withEnabled(boundary.id, true))
            }
            if (catalog.reader.state("$prefix$originStr:$appNpub") == "true" && WorkspaceCatalog.selected(catalog) == null) {
                WorkspaceCatalog.saveSelected(catalog, boundary.id)
            }

            // Retire migrated legacy vault after new vault + SQLite partition migration succeeded.
            legacyVaultFile.delete()
            return
        } catch (_: Exception) {
            migrated.keys.close()
        }
    }
}

internal suspend fun AppModel.clearE1ForConnection(connection: ConnectionRecord, workspaces: List<WorkspaceRecord>) {
    if (!BuildConfig.TEST_FORK) return
    for (w in workspaces) {
        val boundary = WorkspaceBoundary.of(connection, w)
        e1VaultFor(boundary).delete()
        E1WorkspaceMode.clearExpected(catalog, boundary)
    }
}

internal suspend fun AppModel.clearAllE1State() {
    if (!BuildConfig.TEST_FORK) return
    for ((key, _) in catalog.reader.statesWithPrefix("e1.expected:")) {
        catalog.writer.setState(key, null)
    }
    File(environment.baseDir, "E1").deleteRecursively()
}
