package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.appdata.TypedRowOp
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import java.time.Instant

/** The host must independently match this identity to its trusted owner before loading a proposal. */
internal suspend fun RoutineSaveBatch.declaration(
    workspace: String, app: String, channel: String, account: String, signer: EventSigner?,
    previous: JsonObject?, previousChannel: String,
): TypedRowOp {
    if (previousChannel != channel) throw RoutineClientException("routine_scope_mismatch")
    fun commitment(digest: String) = RoutineCanonicalJson.encode(buildJsonObject {
        put("app_npub", app)
        put("channel_id", channel.lowercase())
        put("definition_sha256", digest)
        put("type", "ambulando.routine.v1")
        put("workspace_id", workspace.lowercase())
    })
    fun valid(event: NostrEvent, digest: String) =
        NostrKeys.npub(event.pubkey) == account && event.kind == 27187 && event.tags.isEmpty() &&
            event.content == commitment(digest) && SignatureVerifier.verify(event)

    val expected = previous?.let { row ->
        val number = flexibleLong(row["row_version"])
        val prior = RoutineCanonicalJson.parseObjectOrNull(row.string("payload"))
        if (row.string("workspace_id") != workspace || row.string("id") != routineId ||
            row.string("container_id") != previousChannel || number == null || number <= 0 ||
            prior?.string("routine_id") != routineId ||
            (flexibleLong(prior["version_no"]) ?: Long.MAX_VALUE) !in 1L until versionNo.toLong()
        ) throw RoutineClientException("routine_conflict")
        val priorProof = runCatching { Json.decodeFromJsonElement<NostrEvent>(prior.getValue("owner_proof")) }.getOrNull()
        if (priorProof == null || !valid(priorProof, RoutineCodec.definitionSha256(JsonObject(prior - "owner_proof"))))
            throw RoutineClientException("invalid_routine_signature")
        number.toString()
    }
    val proof = signer?.sign(NostrEventTemplate(27187, emptyList(), commitment(definitionSha256)))
        ?: throw RoutineClientException("routine_signer_required")
    if (!valid(proof, definitionSha256)) throw RoutineClientException("invalid_routine_signature")
    val payload = JsonPrimitive(RoutineCanonicalJson.encode(JsonObject(editionPayload + ("owner_proof" to proof.toJsonObject()))))
    if (RoutineCanonicalJson.encode(payload).encodeToByteArray().size > 65536)
        throw RoutineCodecException("payload_too_large", "Signed Routine definition exceeds 64 KiB.")
    return TypedRowOp("routine_declarations", routineId, if (expected == null) "insert" else "update",
        expected ?: "0", buildJsonObject { put("payload", payload) },
        container = channel.takeIf { expected == null })
}

/** Observation only. History is never an instruction, approval or delivery receipt. */
internal fun localHistory(rows: List<JsonObject>, versions: Map<String, RoutineVersionRecord>): List<RoutineRunRecord> {
    data class Event(val id: String, val run: String, val version: RoutineVersionRecord, val step: String?,
                     val state: String, val time: Long, val payload: JsonObject) {
        val timestamp get() = Instant.ofEpochMilli(time).toString()
    }
    val events = historyRows(rows).mapNotNull { row ->
        val payload = RoutineCanonicalJson.parseObjectOrNull(row.string("payload")) ?: return@mapNotNull null
        val version = versions[payload.string("version_id")] ?: return@mapNotNull null
        val run = payload.string("run_id") ?: return@mapNotNull null
        val time = flexibleLong(payload["timestamp_ms"]) ?: return@mapNotNull null
        val state = payload.string("state") ?: return@mapNotNull null
        if (version.channelId != row.string("container_id") || version.routineId != payload.string("routine_id") ||
            version.versionNo.toLong() != flexibleLong(payload["version_no"]) || !isUUID(run) ||
            state !in setOf("started", "succeeded", "failed", "uncertain", "cancelled", "interrupted")
        ) return@mapNotNull null
        Event(row.string("id") ?: return@mapNotNull null, run, version, payload.string("step_key"), state, time, payload)
    }
    return events.sortedWith(compareBy<Event> { it.time }.thenBy { it.state != "started" })
        .groupBy { it.version.id to it.run }.values.mapNotNull { group ->
            val run = group.filter { it.step == null }
            val first = run.firstOrNull() ?: return@mapNotNull null
            val last = run.last()
            val steps = group.filter { it.step != null }.groupBy { it.step!! }.map { (key, records) ->
                val end = records.last()
                RoutineStepResultRecord(end.id, first.run, key, records.count { it.state == "started" }.coerceAtLeast(1),
                    end.state, end.payload["outputs"]?.toString().orEmpty(), end.payload.toString(), end.payload.string("error"),
                    records.first().timestamp, end.timestamp.takeIf { end.state != "started" })
            }
            RoutineRunRecord(first.run, first.version.routineId, first.version.id, first.version.channelId,
                null, null, first.version.assignedDeviceId, "local", last.state, first.timestamp, first.timestamp,
                last.timestamp.takeIf { last.state != "started" }, "", last.payload.string("error"), steps,
                outputs = last.payload["outputs"]?.toString())
        }
}

/** Only complete, channel-scoped, byte-identical sets become visible. Bound each decoded event to 5,760,000 bytes. */
internal fun historyRows(rows: List<JsonObject>): List<JsonObject> {
    val result = mutableListOf<JsonObject>()
    val groups = mutableMapOf<Pair<String, String>, MutableList<JsonObject>>()
    for (row in rows) {
        val payload = RoutineCanonicalJson.parseObjectOrNull(row.string("payload")) ?: continue
        if (payload.string("type") != "ambulando.routine.chunk.v1") {
            result.add(row)
            continue
        }
        val event = payload.string("event_id") ?: continue
        val channel = row.string("container_id") ?: continue
        if (isUUID(event)) groups.getOrPut(channel to event) { mutableListOf() }.add(payload)
    }
    for ((key, parts) in groups) {
        if (parts.size !in 1..128) continue
        val digest = parts.first().string("sha256") ?: continue
        val sorted = parts.sortedBy { flexibleLong(it["index"]) }
        val bytes = java.io.ByteArrayOutputStream()
        for ((index, part) in sorted.withIndex()) {
            if (part.string("sha256") != digest || flexibleLong(part["count"]) != parts.size.toLong() ||
                flexibleLong(part["index"]) != index.toLong()) break
            val data = part.string("data_base64") ?: break
            if (data.length > 60000) break
            val chunk = runCatching { java.util.Base64.getDecoder().decode(data) }.getOrNull() ?: break
            if (chunk.isEmpty() || (index != sorted.lastIndex && chunk.size != 45000)) break
            bytes.write(chunk)
            if (index != sorted.lastIndex) continue
            val complete = bytes.toByteArray()
            if (Sha256Hex.of(complete) != digest) break
            val json = runCatching { complete.decodeToString(throwOnInvalidSequence = true) }.getOrNull() ?: break
            result.add(buildJsonObject {
                put("id", key.second)
                put("container_id", key.first)
                put("payload", json)
            })
        }
    }
    return result
}
