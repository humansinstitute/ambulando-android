package studio.otherstuff.ambulando.core.e1

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

private fun sha256Hex(bytes: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))

/**
 * Migrates verified build-165 `E1Pilot` local state (keys + pending encrypted edits) into the ordinary
 * per-boundary vault and SQLite partition outbox/write queue without any hardcoded host.
 */
object E1LegacyUpgrade {
    data class MigratedWorkspace(
        val origin: String,
        val appNpub: String,
        val workspaceId: String,
        val keys: E1JoinedKeys,
        val legacyOutboxDir: File,
    )

    /** Parses a decrypted build-165 `workspace.sealed` JSON payload and verifies its policy signature and boundary. */
    fun parseLegacyVault(
        plaintext: ByteArray,
        expectedActorHex: String,
        legacyBaseDir: File,
    ): MigratedWorkspace {
        val state = Json.parseToJsonElement(plaintext.decodeToString(throwOnInvalidSequence = true)).jsonObject
        val boundaryArr = state.getValue("boundary").jsonArray.map { it.jsonPrimitive.content }
        require(boundaryArr.size == 3 && boundaryArr[1] == expectedActorHex) { "Legacy vault boundary mismatch" }
        val origin = boundaryArr[0]
        val appNpub = boundaryArr[2]
        val policy = Json.decodeFromJsonElement<NostrEvent>(state.getValue("policy"))
        require(SignatureVerifier.verify(policy)) { "Legacy vault policy signature invalid" }
        val ws = Json.decodeFromString<List<String>>(policy.content)[2]
        require(uuid4.matches(ws)) { "Legacy vault workspace invalid" }
        val ids = Json.decodeFromJsonElement<Map<Long, String>>(state.getValue("ids"))
        val bag = Json.decodeFromJsonElement<Map<Long, String>>(state.getValue("keys"))
        val decoded = linkedMapOf<Long, ByteArray>()
        try {
            for ((epoch, encoded) in bag) decoded[epoch] = decode32(encoded)
            val rootHash = sha256Hex(Json.encodeToString(boundaryArr).toByteArray())
            val outboxDir = File(File(File(legacyBaseDir, rootHash), ws), "outbox")
            return MigratedWorkspace(origin, appNpub, ws, E1JoinedKeys(policy, decoded, ids), outboxDir)
        } catch (e: Throwable) {
            decoded.values.forEach { it.fill(0) }
            throw e
        }
    }

    /**
     * Imports verified pending build-165 encrypted edits from [outboxDir] into the boundary's ordinary SQLite
     * [partition] (`outbox` for messages, `writes` for tasks/docs) preserving their exact frozen signed manifests and
     * ciphertext containers. Idempotent: tracks migrated event ids in partition `app_state`.
     */
    suspend fun importPendingEdits(
        outboxDir: File,
        connection: ConnectionRecord,
        boundary: WorkspaceBoundary,
        actorHex: String,
        keys: E1JoinedKeys,
        partition: LocalStore,
    ): Int {
        if (!outboxDir.isDirectory) return 0
        val files = outboxDir.listFiles().orEmpty()
            .filter { it.isFile && hex64.matches(it.name) }
            .sortedBy { it.lastModified() }
        var imported = 0
        for (file in files) {
            val marker = "e1.migrated165:${file.name}"
            if (partition.reader.state(marker) != null) {
                file.delete()
                continue
            }
            val ok = runCatching {
                val entry = Json.parseToJsonElement(file.readText()).jsonObject
                val event = Json.decodeFromJsonElement<NostrEvent>(entry.getValue("m_event"))
                require(event.id == file.name && event.pubkey == actorHex && SignatureVerifier.verify(event))
                val manifest = E1Revision.verifyManifest(event)
                require(manifest.workspaceId == boundary.workspaceId)
                val b64 = entry.string("container_b64url") ?: error("Missing container")
                val bytes = Base64.getUrlDecoder().decode(b64)
                require(sha256Hex(bytes) == manifest.contentDigest)

                // Decrypt locally to populate human-readable queue labels/preview in SQLite while preserving exact frozen ciphertext.
                val plain = E1Revision(
                    boundary.workspaceId, manifest.family, manifest.recordId, manifest.revisionUuid,
                    actorHex, manifest.channelId, manifest.scopeId, manifest.threadId, manifest.threadMode,
                    manifest.previousRevision, manifest.baseRowVersion,
                ).open(keys, event, bytes)

                try {
                    when (manifest.family) {
                        "message" -> {
                            val decoded = E1PayloadCodec.decodeMessage(plain)
                            val threadId = if (manifest.threadMode == "reply") manifest.threadId else null
                            val target = ChatTarget(connection.id, boundary.workspaceId, manifest.channelId, threadId)
                            val frozenWire = buildJsonObject {
                                if (manifest.threadMode == "reply") put("thread_id", manifest.threadId) else put("create_thread", true)
                                put("expected_policy_generation", manifest.policyGeneration)
                                put("e1", buildJsonObject {
                                    put("m_event", event.toJsonObject())
                                    put("container_b64url", b64)
                                })
                            }.toString().toByteArray(Charsets.UTF_8)
                            partition.writer.enqueueSend(
                                target = target,
                                origin = connection.origin,
                                signerNpub = connection.signerNpub,
                                appNpub = boundary.appNpub,
                                body = decoded.body,
                                mentions = E1PayloadCodec.mentionsFromJson(JsonArray(decoded.mentions)),
                                id = manifest.recordId,
                                preserveDraft = true,
                                once = true,
                            )
                            partition.writer.freezeOutbox(manifest.recordId, frozenWire)
                        }
                        "task" -> {
                            val decoded = E1PayloadCodec.decodeTask(plain)
                            val isUpdate = manifest.operation == "update"
                            val frozenWire = buildJsonObject {
                                if (!isUpdate) put("state", "new")
                                put("expected_policy_generation", manifest.policyGeneration)
                                put("e1", buildJsonObject {
                                    put("m_event", event.toJsonObject())
                                    put("container_b64url", b64)
                                })
                            }.toString().toByteArray(Charsets.UTF_8)
                            val payload = if (isUpdate) buildJsonObject {
                                put("channel_id", manifest.channelId)
                                put("patch", buildJsonObject {
                                    put("title", decoded.title)
                                    put("description", decoded.description)
                                    put("priority", decoded.priority)
                                })
                                put("base", buildJsonObject {
                                    put("title", decoded.title)
                                    put("description", decoded.description)
                                    put("priority", decoded.priority)
                                })
                                put("base_row_version", manifest.baseRowVersion.toLongOrNull() ?: 1L)
                                put("e1_migrated_frozen", true)
                            } else buildJsonObject {
                                put("channel_id", manifest.channelId)
                                put("title", decoded.title)
                                put("description", decoded.description)
                                put("priority", decoded.priority.ifBlank { "sand" })
                                put("state", "new")
                                put("e1_migrated_frozen", true)
                            }
                            val kind = if (isUpdate) WriteKind.TASK_PATCH else WriteKind.TASK_CREATE
                            val itemId = if (isUpdate) manifest.operationUuid else manifest.recordId
                            if (partition.reader.writeItem(itemId) == null) {
                                partition.writer.enqueueWrite(
                                    connection, boundary.workspaceId, boundary.appNpub,
                                    WriteIntent(kind, if (isUpdate) manifest.recordId else null, payload),
                                    id = itemId,
                                )
                                partition.writer.freezeWrite(itemId, frozenWire)
                            }
                        }
                        "document" -> {
                            val decoded = E1PayloadCodec.decodeDocument(plain)
                            val isUpdate = manifest.operation == "update"
                            val existingObjectId = entry.string("storage_object_id")?.takeIf { it.isNotBlank() }
                            val frozenDocBlob = buildJsonObject {
                                put("m_event", event.toJsonObject())
                                put("container_b64url", b64)
                                put("expected_policy_generation", manifest.policyGeneration)
                                put("record_id", manifest.recordId)
                                put("channel_id", manifest.channelId)
                                put("operation", manifest.operation)
                                existingObjectId?.let { put("storage_object_id", it) }
                            }.toString().toByteArray(Charsets.UTF_8)
                            val payload = buildJsonObject {
                                put("channel_id", manifest.channelId)
                                put("title", decoded.title)
                                put("content_type", "application/vnd.wingman.document+json")
                                put("file_name", E1RequestGate.NEUTRAL_FILE_NAME)
                                put("staged", "")
                                put("e1_migrated_frozen", true)
                                put("e1_legacy_update", isUpdate)
                                if (isUpdate) put("doc_id", manifest.recordId)
                                existingObjectId?.let { put("e1_storage_object_id", it) }
                            }
                            val itemId = if (isUpdate) manifest.operationUuid else manifest.recordId
                            if (partition.reader.writeItem(itemId) == null) {
                                partition.writer.enqueueWrite(
                                    connection, boundary.workspaceId, boundary.appNpub,
                                    WriteIntent(WriteKind.DOC_CREATE, if (isUpdate) manifest.recordId else null, payload),
                                    id = itemId,
                                )
                                partition.writer.freezeWrite(itemId, frozenDocBlob)
                            }
                        }
                        else -> error("Unsupported migrated family")
                    }
                } finally {
                    plain.fill(0)
                }
            }.isSuccess
            if (ok) {
                partition.writer.setState(marker, "1")
                file.delete()
                imported++
            }
        }
        return imported
    }
}
