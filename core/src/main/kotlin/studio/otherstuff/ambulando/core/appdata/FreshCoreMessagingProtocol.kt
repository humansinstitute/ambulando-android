package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Closed native intent validation before any generic mutation is prepared. */
internal object FreshCoreMessagingProtocol {
    fun uuid(id: String): String {
        if (!Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}").matches(id)) throw TowerError.UnsafePath
        return id
    }
    fun closed(input: JsonObject, vararg keys: String) {
        if (input.keys.any { it !in keys }) throw TowerError.Http(422,"fresh_messaging_unknown_field",null)
    }
    fun source(input: JsonObject, boundary: WorkspaceBoundary, channel: String, thread: String?, message: String? = null, version: Long? = null): NostrEvent {
        val body = input.string("body") ?: throw TowerError.Malformed("fresh messaging body")
        if (body != body.trim() || body.length > 16000) throw TowerError.Malformed("fresh messaging body")
        val signature = input.obj("message_signature") ?: throw TowerError.Malformed("fresh messaging signature")
        val original = signature.obj("nostr_event") ?: throw TowerError.Malformed("fresh messaging signature")
        val event = try { WireJson.decodeFromString<NostrEvent>(original.toString()) } catch (_: Exception) { throw TowerError.Malformed("fresh messaging signature") }
        if (!SignatureVerifier.verify(event) || event.kind != 33358 || event.content != body || NostrKeys.npub(event.pubkey) != boundary.signerNpub ||
            signature.string("signer_npub") != boundary.signerNpub || signature.string("body_sha256") != Sha256Hex.of(body) || flexibleLong(signature["version"]) != 1L) throw TowerError.Malformed("fresh messaging signature")
        val expected = linkedMapOf("protocol" to "flightdeck_pg_message_instruction", "body_sha256" to Sha256Hex.of(body), "workspace_id" to boundary.workspaceId,"channel_id" to channel)
        thread?.let { expected["thread_id"] = it }
        message?.let { expected["message_id"] = it }
        version?.let { expected["revision"] = (it + 1).toString() }
        for (key in setOf("protocol","body_sha256","workspace_id","channel_id","thread_id","message_id","revision")) {
            val actual = event.tags.filter { it.firstOrNull() == key }
            if (actual != (expected[key]?.let { listOf(listOf(key,it)) } ?: emptyList<List<String>>())) throw TowerError.Malformed("fresh messaging signature binding")
        }
        return event
    }
    /** Structured authority and canonical visible token must agree exactly, including label and npub. */
    fun mentions(body: String, input: JsonObject): List<JsonObject> {
        val encoded = input["mentions"] ?: JsonArray(emptyList())
        val rows = (encoded as? JsonArray)?.map { it as? JsonObject ?: throw TowerError.Malformed("fresh mention") } ?: throw TowerError.Malformed("fresh mentions")
        if (rows.size > 32) throw TowerError.Malformed("fresh mention limit")
        val tokens = Regex("@\\[([^\\]\\r\\n]+)]\\(mention:(person|agent):([^()\\s]+)\\)").findAll(body).map { match ->
            Triple(match.groupValues[2],match.groupValues[3],match.groupValues[1])
        }.toSet()
        val seen = mutableSetOf<Pair<String,String>>()
        for (mention in rows) {
            closed(mention,"type","npub","label")
            val type = mention.string("type"); val npub = mention.string("npub"); val label = mention.string("label")
            if (type !in setOf("person","agent") || npub == null || !NostrKeys.isValidNpub(npub) || label.isNullOrBlank() || label.length > 256 ||
                Triple(type,npub,label) !in tokens || !seen.add(type!! to npub)) throw TowerError.Http(422,"fresh_mention_binding_mismatch",null)
        }
        if (tokens != rows.map { Triple(it.string("type"),it.string("npub"),it.string("label")) }.toSet()) throw TowerError.Http(422,"fresh_mention_binding_mismatch",null)
        return rows
    }
}
