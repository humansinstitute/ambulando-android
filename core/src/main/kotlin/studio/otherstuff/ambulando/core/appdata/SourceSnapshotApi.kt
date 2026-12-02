package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import kotlinx.serialization.json.JsonObject

/** A port for the existing network owner. No independent timers, cache, signer or journal. */
class SourceSnapshotApi(private val client: TowerClient, private val context: SourceSnapshots.Context) {
    /**
     * The owner supplies fresh capabilities and a context-generation fence. Default release pins hold every provider
     * BEFORE any network request. Fixture-injected identities do not alter production approval.
     */
    suspend fun capture(
        capabilities: JsonObject, selection: SourceSnapshots.Selection, parentId: String,
        current: () -> Boolean,
        approved: List<SourceSnapshots.Selection> = SourceSnapshots.approvedInstallations,
        supportedPairs: List<InboxProfiles.Pair> = InboxProfiles.supported,
    ): SourceSnapshots.Capture {
        SourceSnapshots.verifySelection(capabilities, selection, approved)
        val pair = InboxProfiles.verify(capabilities, supportedPairs)
        if (pair.read.version != selection.profileVersion || pair.read.checksum != selection.profileChecksum) throw AppDataFormatError("source_selection_held")
        return SourceSnapshots.capture(context, selection, parentId, current = current, send = { request ->
            val response = client.exchange("POST", request.path, null, request.body.toByteArray(Charsets.UTF_8),
                extraHeaders = mapOf(AppDataApi.PROFILE_HEADER to request.profile))
            SourceSnapshots.Response(response.status, parseJsonObjectOrNull(response.body))
        })
    }
}
