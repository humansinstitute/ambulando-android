package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*

/** Explicit release compatibility, not an inference that an old read profile guarantees client availability. */
object InboxProfiles {
    data class Identity(val version: String, val checksum: String)
    data class Pair(val read: Identity, val storage: Identity)
    sealed interface Discovery {
        data object LegacyWatermarkOnly : Discovery
        /** A proposal for the next capabilities read. It grants no mutation/source authority before verification. */
        data class Verify(val pair: Pair) : Discovery
    }
    val profile2 = Identity("2", "a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf")
    /** Reviewed additive Deck v3 storage manifest. Read profile 3 and its provider identities are still not admitted. */
    val storage3 = Identity("3", "835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc")
    /** Reviewed Typed Personal Inbox storage manifest 3 (extends profile 2; keeps both release-2 tables byte for byte). */
    private val typedInboxStorage3 = Identity("3", "45e24eefaab6f24fc589305d70531112219c2b22a18248d0bbec7d05f65900ab")
    /** Reviewed Typed Chief of Staff storage manifest 4 (extends Inbox v3; keeps both release-2 tables byte for byte). */
    private val chiefOfStaffStorage4 = Identity("4", "68a182d539eebf124b346edcf2c269afe5c083d63c6e982bd5ed6177f9809ea5")
    /** Reviewed Typed Chief of Staff storage manifest 5 (column-only over version 4: topic keywords, last human activity, source author kind). */
    private val chiefOfStaffStorage5 = Identity("5", "088ba18c34087c594741212f2fc410a7da47decceb75d54f10b76b9ed7837abd")
    /** Reviewed Routines channel storage manifest 6 (extends Chief of Staff v5; keeps both release-2 tables byte for byte). */
    private val routinesStorage6 = Identity("6", RoutinesSchema.SHA256)
    /**
     * Reviewed Agents storage manifest 7 (extends Routines v6; every earlier table unchanged), admitted only at the exact digest of
     * the bundled release, which is verified on load. Without that bundle nothing at version 7 is admitted.
     */
    private val agentsStorage7 = studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile.bundled?.let { Identity(it.version.toString(), it.sha256) }
    /**
     * Exact release compatibility: profile 2 reads against storage 2, or against the reviewed additive storage 3/4/5/6 manifests
     * (Deck v3, Typed Personal Inbox v3, Chief of Staff v4/v5, Routines v6 and Agents v7). Profile 2 stays immutable and is always the proposed read,
     * so a frozen attempt keeps its header. No 3/3 or 4/4 read profile is admitted; future pairs are injected only in fixtures.
     */
    val supported: List<Pair> = listOf(
        Pair(profile2, storage3),
        Pair(profile2, typedInboxStorage3),
        Pair(profile2, chiefOfStaffStorage4),
        Pair(profile2, chiefOfStaffStorage5),
        Pair(profile2, routinesStorage6),
    ) + listOfNotNull(agentsStorage7?.let { Pair(profile2, it) },
        RoutinesSchema.stepData?.review?.let { Pair(profile2, Identity(it.version.toString(), it.sha256)) },
        RoutinesSchema.approvals?.review?.let { Pair(profile2, Identity(it.version.toString(), it.sha256)) }) + listOf(
        Pair(profile2, Identity("10", RoutinesSchema.LOCAL_SHA)),
        Pair(profile2, Identity("12", RoutinesSchema.HISTORY_SHA)),
        Pair(profile2, Identity("11", RoutinesSchema.QUICK_SHA)),
        Pair(profile2, profile2),
    )
    private fun fail(): Nothing = throw AppDataFormatError("inbox_profile_mismatch")
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.identity(prefix: String) = Identity(text("${prefix}version") ?: fail(), text("${prefix}sha256") ?: fail())
    private fun contract(capabilities: JsonObject) {
        if (capabilities.text("contract") != "app-data-v5" || capabilities.text("app_slug") != "ambulando" || capabilities["ready"] != JsonPrimitive(true)) fail()
    }

    /** Run against the headerless capabilities response first. Never probes profile 3 on storage 2 by guessing. */
    fun discover(capabilities: JsonObject, pairs: List<Pair> = supported): Discovery {
        contract(capabilities)
        val readVersion = capabilities.text("manifest_version") ?: fail()
        val storageVersion = capabilities.text("storage_manifest_version") ?: readVersion
        if (readVersion == "1" && storageVersion == "1") return Discovery.LegacyWatermarkOnly
        val storage = if (capabilities["storage_manifest_version"] == null) capabilities.identity("manifest_") else capabilities.identity("storage_manifest_")
        return Discovery.Verify(pairs.firstOrNull { it.storage == storage } ?: fail())
    }

    /** Verify read/storage identity after the proposed read. The caller still validates table bindings and permissions. */
    fun verify(capabilities: JsonObject, pairs: List<Pair> = supported): Pair {
        contract(capabilities)
        val read = capabilities.identity("manifest_")
        val storage = capabilities.identity("storage_manifest_")
        val pair = pairs.firstOrNull { it.read == read && it.storage == storage } ?: fail()
        val profile = capabilities["read_profile"] as? JsonObject ?: fail()
        if (profile.text("version") != read.version || profile["verified"] != JsonPrimitive(true)) fail()
        return pair
    }
}
