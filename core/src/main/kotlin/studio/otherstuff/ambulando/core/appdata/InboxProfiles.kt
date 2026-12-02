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
    /** Additive storage manifest 3. Read profile 3 and its provider identities are still not admitted. */
    val storage3 = Identity("3", "835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc")
    /**
     * Exact release compatibility: profile 2 reads against storage 2, or against the additive storage 3. Profile 2 stays
     * immutable and is always the proposed read, so a frozen attempt keeps its header. No 3/3 pair is admitted; future
     * pairs are injected only in protocol fixtures.
     */
    val supported: List<Pair> = listOf(Pair(profile2, storage3), Pair(profile2, profile2))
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
