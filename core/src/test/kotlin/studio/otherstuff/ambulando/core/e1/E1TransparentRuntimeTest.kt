package studio.otherstuff.ambulando.core.e1

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.docs.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.support.MemorySecretStore
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.*

class E1TransparentRuntimeTest {
    @get:Rule val temp = TemporaryFolder()

    private val origin = "https://nstack-test.example"
    private val appNpub = NostrKeys.npub(NostrKeys.publicKeyHex(ByteArray(32) { 9 }))!!
    private val ordinaryWsId = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val encryptedWsId = "8c321556-826e-463b-8805-6451b0ae75de"
    private val scopeId = "33333333-3333-4333-8333-333333333333"
    private val channelId = "44444444-4444-4444-8444-444444444444"
    private val issuerSecret = ByteArray(32) { 1 }
    private val issuerPub = NostrKeys.publicKeyHex(issuerSecret)
    private val capabilitiesDigest = "aebb83eb17cbd53c3ee5382d88c9de301c47cde5eca708d03b1f91e13647f9e3"

    private fun b64url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun sha256(bytes: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(data)
    }

    private fun proof(key: ByteArray, purpose: String, ws: String, epoch: String, id: String, fields: List<String>? = null): String {
        val info = Json.encodeToString(listOf(purpose, "1", ws, epoch, id)).toByteArray()
        val prk = hmacSha256(ByteArray(32), key)
        val derived = hmacSha256(prk, info + 1.toByte())
        val out = if (fields == null) derived else hmacSha256(derived, Json.encodeToString(fields.dropLast(1) + "").toByteArray())
        return b64url(out)
    }

    private fun sign9340(label: String, fields: List<String>, secret: ByteArray, createdAt: Long): NostrEvent =
        NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol", "$label-v1")), Json.encodeToString(fields), createdAt), secret)

    private fun sign9340Json(label: String, array: JsonArray, secret: ByteArray, createdAt: Long): NostrEvent =
        NostrKeys.sign(NostrEventTemplate(9340, listOf(listOf("protocol", "$label-v1")), array.toString(), createdAt), secret)

    private data class SyntheticGovernance(
        val epoch1Key: ByteArray,
        val epoch1Id: String,
        val epoch1Event: NostrEvent,
        val policy1Event: NostrEvent,
        val epoch2Key: ByteArray,
        val epoch2Id: String,
        val epoch2Event: NostrEvent,
        val policy2Event: NostrEvent,
        val rollGrantEvent: NostrEvent,
        val keysAtEpoch1: E1JoinedKeys,
    )

    private fun buildGovernance(workspaceId: String, memberPub: String): SyntheticGovernance {
        val epoch1Key = ByteArray(32) { 0x11 }
        val epoch1Id = "10000000-0000-4000-8000-000000000001"
        val commit1 = proof(epoch1Key, "nstack-key-commit", workspaceId, "1", epoch1Id)
        val e1Fields = listOf("nstack-epoch", "1", workspaceId, "1", epoch1Id, commit1, "", issuerPub, "10000000-0000-4000-8000-000000000011", "")
        val e1Event = sign9340("nstack-epoch", e1Fields, issuerSecret, 1000)

        val p1Base = listOf(
            "nstack-policy", "1", workspaceId, "1", "", "encrypted_active", "1", epoch1Id, e1Event.id,
            capabilitiesDigest, "1", "all_retained", "none", issuerPub, "10000000-0000-4000-8000-000000000021", "",
        )
        val p1Proof = proof(epoch1Key, "nstack-policy-proof", workspaceId, "1", epoch1Id, p1Base)
        val p1Event = sign9340("nstack-policy", p1Base.dropLast(1) + p1Proof, issuerSecret, 1001)

        val epoch2Key = ByteArray(32) { 0x22 }
        val epoch2Id = "10000000-0000-4000-8000-000000000002"
        val commit2 = proof(epoch2Key, "nstack-key-commit", workspaceId, "2", epoch2Id)
        val e2Base = listOf("nstack-epoch", "1", workspaceId, "2", epoch2Id, commit2, e1Event.id, issuerPub, "10000000-0000-4000-8000-000000000012", "")
        val e2Proof = proof(epoch1Key, "nstack-epoch-proof", workspaceId, "2", epoch1Id, e2Base)
        val e2Event = sign9340("nstack-epoch", e2Base.dropLast(1) + e2Proof, issuerSecret, 2000)

        val p2Base = listOf(
            "nstack-policy", "1", workspaceId, "2", p1Event.id, "encrypted_active", "2", epoch2Id, e2Event.id,
            capabilitiesDigest, "2", "all_retained", "rolled", issuerPub, "10000000-0000-4000-8000-000000000022", "",
        )
        val p2Proof = proof(epoch2Key, "nstack-policy-proof", workspaceId, "2", epoch2Id, p2Base)
        val p2Event = sign9340("nstack-policy", p2Base.dropLast(1) + p2Proof, issuerSecret, 2001)

        val grantCreatedAt = 2002L
        val grantUuid = "10000000-0000-4000-8000-000000000032"
        val entry = JsonArray(listOf("2", epoch2Id, commit2, e2Event.id).map(::JsonPrimitive))
        val bagRow = JsonArray(listOf("2", epoch2Id, commit2, e2Event.id, b64url(epoch2Key)).map(::JsonPrimitive))
        val sharedPrefix = listOf(
            JsonPrimitive("1"), JsonPrimitive(workspaceId), JsonPrimitive(memberPub), JsonPrimitive(issuerPub),
            JsonPrimitive(grantUuid), JsonPrimitive(""), JsonPrimitive(""), JsonPrimitive("epoch_roll"),
            JsonPrimitive("2"), JsonPrimitive(grantCreatedAt.toString()),
        )
        val bagJson = JsonArray(listOf(JsonPrimitive("nstack-key-bag")) + sharedPrefix + listOf(JsonArray(listOf(bagRow)))).toString()
        val wrapped = Nip44Self.encrypt(issuerSecret, bagJson, Hex.decode(memberPub)!!)
        val grantArr = JsonArray(listOf(JsonPrimitive("nstack-key-grant")) + sharedPrefix + listOf(JsonArray(listOf(entry)), JsonPrimitive(wrapped)))
        val rollGrant = sign9340Json("nstack-key-grant", grantArr, issuerSecret, grantCreatedAt)

        val keys1 = E1JoinedKeys(p1Event, mapOf(1L to epoch1Key.copyOf()), mapOf(1L to epoch1Id))
        return SyntheticGovernance(epoch1Key, epoch1Id, e1Event, p1Event, epoch2Key, epoch2Id, e2Event, p2Event, rollGrant, keys1)
    }

    private class MemoryE1Vault : E1Vault {
        private var data: ByteArray? = null
        override fun read(): ByteArray? = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
        override fun delete() { data?.fill(0); data = null }
    }

    private inner class FakeDualNStack(private val gov: SyntheticGovernance) : HttpTransport {
        @Volatile var offline = false
        @Volatile var rotated = false
        @Volatile var injectUnsignedMessage = false
        val seenRequests = mutableListOf<Pair<String, String>>()
        val seenEncryptedBodies = mutableListOf<String>()
        val seenStorageBlobs = mutableMapOf<String, ByteArray>()
        val storageMeta = mutableMapOf<String, Pair<Long, String>>()
        val ordinaryMessages = mutableListOf<JsonObject>()
        val encryptedMessages = mutableListOf<JsonObject>()
        val encryptedTasks = mutableListOf<JsonObject>()
        val encryptedDocs = mutableListOf<JsonObject>()
        private var seq = 0

        override suspend fun send(request: HttpRequest): HttpResponse = synchronized(this) {
            if (offline) throw java.io.IOException("Simulated offline")
            val uri = URI(request.url)
            val path = uri.rawPath.orEmpty()
            seenRequests.add(request.method to path)
            val bodyText = request.body?.decodeToString().orEmpty()
            if (path.contains(encryptedWsId) && request.method != "GET") {
                seenEncryptedBodies.add(bodyText)
            }
            fun json(obj: JsonElement, status: Int = 200) = HttpResponse(status, obj.toString().toByteArray())

            if (path == "/.well-known/nstack.json") {
                return@synchronized json(buildJsonObject {
                    put("schema", "org.wingman.nstack.services")
                    put("schema_version", 1)
                    put("services", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "tower"); put("kind", "tower"); put("endpoint", origin)
                            put("protocols", buildJsonArray { add("nip-98") })
                            put("capabilities", buildJsonArray { add("flightdeck.pg") })
                        })
                    })
                })
            }

            if (path == "/api/v4/flightdeck-pg/workspaces") {
                return@synchronized json(buildJsonObject {
                    put("workspaces", buildJsonArray {
                        add(buildJsonObject {
                            put("identity", buildJsonObject { put("workspace_id", ordinaryWsId); put("app_npub", appNpub) })
                            put("label", "Ordinary Workspace")
                            put("capabilities", buildJsonArray { add("pg_workspace_sync") })
                        })
                        add(buildJsonObject {
                            put("identity", buildJsonObject { put("workspace_id", encryptedWsId); put("app_npub", appNpub) })
                            put("label", "Encrypted Workspace")
                            put("capabilities", buildJsonArray { add("pg_workspace_sync"); add("workspace_e1_v1") })
                            put("e1", buildJsonObject { put("mode", "encrypted_active") })
                        })
                    })
                })
            }

            if (path.startsWith("/api/v4/storage/")) {
                val rest = path.removePrefix("/api/v4/storage/")
                if (rest.endsWith("/content") && request.method == "GET") {
                    val id = rest.removeSuffix("/content")
                    val blob = seenStorageBlobs[id] ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                    return@synchronized HttpResponse(200, blob)
                }
                if (rest.endsWith("/complete") && request.method == "POST") {
                    val id = rest.removeSuffix("/complete")
                    val req = Json.parseToJsonElement(bodyText).jsonObject
                    storageMeta[id] = req.getValue("size_bytes").jsonPrimitive.long to req.getValue("sha256_hex").jsonPrimitive.content
                    return@synchronized json(buildJsonObject { put("completed_at", "2026-12-13T00:00:00.000Z") })
                }
                val id = rest
                if (request.method == "PUT") {
                    val req = Json.parseToJsonElement(bodyText).jsonObject
                    seenStorageBlobs[id] = Base64.getDecoder().decode(req.getValue("base64_data").jsonPrimitive.content)
                    return@synchronized json(JsonObject(emptyMap()))
                }
                if (request.method == "GET") {
                    val meta = storageMeta[id] ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                    return@synchronized json(buildJsonObject {
                        put("id", id); put("completed_at", "2026-12-13T00:00:00.000Z")
                        put("size_bytes", meta.first); put("sha256_hex", meta.second); put("is_public", false)
                    })
                }
            }

            val ws = path.removePrefix("/api/v4/flightdeck-pg/workspaces/").substringBefore('/')
            val sub = path.removePrefix("/api/v4/flightdeck-pg/workspaces/$ws")
            val isEnc = ws == encryptedWsId

            if (sub == "/encryption/state") {
                val policies = if (rotated) listOf(gov.policy1Event.toJsonObject(), gov.policy2Event.toJsonObject()) else listOf(gov.policy1Event.toJsonObject())
                val epochs = if (rotated) listOf(gov.epoch1Event.toJsonObject(), gov.epoch2Event.toJsonObject()) else listOf(gov.epoch1Event.toJsonObject())
                return@synchronized json(buildJsonObject {
                    put("mode", "encrypted_active")
                    put("policies", JsonArray(policies))
                    put("epochs", JsonArray(epochs))
                })
            }
            if (sub == "/encryption/grants") {
                val grants = if (rotated) listOf(gov.rollGrantEvent.toJsonObject()) else emptyList()
                return@synchronized json(buildJsonObject { put("grants", JsonArray(grants)) })
            }
            if (sub == "/scopes") {
                return@synchronized json(buildJsonObject {
                    put("scopes", buildJsonArray {
                        add(buildJsonObject { put("workspace_id", ws); put("id", scopeId); put("name", "General"); put("updated_at", "2026-12-13T00:00:00.000Z") })
                    })
                })
            }
            if (sub == "/scopes/$scopeId/channels") {
                return@synchronized json(buildJsonObject {
                    put("channels", buildJsonArray {
                        add(buildJsonObject { put("workspace_id", ws); put("id", channelId); put("scope_id", scopeId); put("name", "general"); put("updated_at", "2026-12-13T00:00:00.000Z") })
                    })
                })
            }
            if (sub == "/members") return@synchronized json(buildJsonObject { put("members", JsonArray(emptyList())) })
            if (sub == "/me/scope-order") return@synchronized json(buildJsonObject { put("scope_order", buildJsonObject { put("scope_ids", JsonArray(listOf(JsonPrimitive(scopeId)))) }) })
            if (sub == "/sync") return@synchronized json(buildJsonObject { put("through_cursor", "ev-$seq") })
            if (sub == "/events") return@synchronized json(buildJsonObject { put("events", JsonArray(emptyList())); put("next_cursor", "ev-$seq") })
            if (sub == "/resource-view-states") return@synchronized json(buildJsonObject { put("states", JsonArray(emptyList())) })
            if (sub == "/edit-leases") return@synchronized HttpResponse(404, "{}".toByteArray())
            if (sub == "/edit-leases/acquire") {
                val req = Json.parseToJsonElement(bodyText).jsonObject
                return@synchronized json(buildJsonObject {
                    put("lease", buildJsonObject {
                        put("id", "66666666-6666-4666-8666-666666666666")
                        put("lease_token", "fixture-lease-token-1234567890")
                        put("entity_id", req.getValue("entity_id"))
                        put("expires_at", "2026-12-13T01:00:00.000Z")
                    })
                })
            }
            if (sub.startsWith("/edit-leases/") && sub.endsWith("/release")) return@synchronized json(JsonObject(emptyMap()))
            if (sub == "/storage/prepare") {
                val objectId = UUID.randomUUID().toString()
                return@synchronized json(buildJsonObject {
                    put("object_id", objectId)
                    put("upload_url", "$origin/api/v4/storage/$objectId")
                    put("is_public", false)
                })
            }

            if (sub.startsWith("/messages/") && request.method == "GET") {
                val row = encryptedMessages.single { it.string("id") == sub.substringAfterLast('/') }
                return@synchronized json(buildJsonObject { put("message", JsonObject(row - "thread_source_message_id")) })
            }
            if (sub.endsWith("/relationships")) {
                return@synchronized json(buildJsonObject {
                    put("workspace_id", ws)
                    put("task", encryptedTasks.first())
                    put("tasks", JsonArray(encryptedTasks))
                })
            }
            // Messages (paged on GET)
            if (sub == "/channels/$channelId/messages" && request.method == "GET") {
                val list = if (isEnc) encryptedMessages.toMutableList() else ordinaryMessages.toMutableList()
                if (isEnc && injectUnsignedMessage) {
                    list.add(buildJsonObject {
                        put("id", "99999999-9999-4999-8999-999999999999")
                        put("workspace_id", encryptedWsId)
                        put("channel_id", channelId)
                        put("body", "MALICIOUS HOST PLAINTEXT INJECTION")
                        put("created_at", "2026-12-13T00:00:01.000Z")
                        put("updated_at", "2026-12-13T00:00:01.000Z")
                        put("row_version", 1)
                    })
                }
                val cursor = uri.rawQuery.orEmpty().substringAfter("cursor=", "").substringBefore('&')
                val start = cursor.removePrefix("p").toIntOrNull() ?: 0
                val pageSize = 2
                val slice = list.drop(start).take(pageSize)
                val next = if (start + pageSize < list.size) "p${start + pageSize}" else null
                return@synchronized json(buildJsonObject {
                    put("messages", JsonArray(slice))
                    next?.let { put("next_cursor", it) }
                })
            }
            if (sub == "/channels/$channelId/threads" && request.method == "GET") {
                val threads = if (isEnc) listOf(buildJsonObject {
                    put("id", "77777777-7777-4777-8777-777777777777")
                    put("workspace_id", encryptedWsId)
                    put("channel_id", channelId)
                    put("title", "UNTRUSTED HOST THREAD TITLE")
                    put("latest", "UNTRUSTED HOST SNIPPET")
                    put("row_version", 1)
                    put("updated_at", "2026-12-13T00:00:00.000Z")
                }) else emptyList()
                return@synchronized json(buildJsonObject { put("threads", JsonArray(threads)) })
            }
            if (sub.startsWith("/threads/") && request.method == "GET") {
                val tid = sub.removePrefix("/threads/")
                return@synchronized json(buildJsonObject {
                    put("thread", buildJsonObject {
                        put("id", tid); put("workspace_id", ws); put("channel_id", channelId)
                        put("row_version", 1); put("updated_at", "2026-12-13T00:00:00.000Z")
                    })
                })
            }
            if (sub == "/channels/$channelId/messages" && request.method == "POST") {
                val req = Json.parseToJsonElement(bodyText).jsonObject
                if (!isEnc) {
                    val row = buildJsonObject {
                        put("id", req.string("client_request_id") ?: UUID.randomUUID().toString())
                        put("workspace_id", ws); put("channel_id", channelId)
                        put("body", req.getValue("body"))
                        put("client_request_id", req.getValue("client_request_id"))
                        put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z"); put("row_version", 1)
                    }
                    ordinaryMessages.add(row)
                    return@synchronized json(buildJsonObject { put("message", row) }, 201)
                }
                val expectedGen = req.getValue("expected_policy_generation").jsonPrimitive.long
                val activeGen = if (rotated) 2L else 1L
                if (expectedGen != activeGen) {
                    return@synchronized json(buildJsonObject { put("code", "stale_epoch") }, 409)
                }
                val e1 = req.getValue("e1").jsonObject
                val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                val row = buildJsonObject {
                    put("id", h[6]); put("workspace_id", ws); put("channel_id", channelId); put("scope_id", scopeId)
                    put("thread_id", h[13])
                    if (h[19] == "root") put("thread_source_message_id", h[6])
                    put("body", "[encrypted]")
                    put("created_at", "2026-12-13T00:00:${String.format("%02d", ++seq)}.000Z")
                    put("updated_at", "2026-12-13T00:00:${String.format("%02d", seq)}.000Z")
                    put("row_version", 1)
                    put("metadata", buildJsonObject { put("e1", e1) })
                }
                encryptedMessages.removeAll { it.string("id") == h[6] }
                encryptedMessages.add(row)
                return@synchronized json(buildJsonObject { put("message", row) }, 201)
            }

            // Tasks
            if (sub == "/channels/$channelId/tasks" && request.method == "GET") {
                return@synchronized json(buildJsonObject { put("tasks", JsonArray(if (isEnc) encryptedTasks else emptyList())) })
            }
            if (sub == "/channels/$channelId/tasks" && request.method == "POST") {
                val req = Json.parseToJsonElement(bodyText).jsonObject
                val e1 = req.getValue("e1").jsonObject
                val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                val row = buildJsonObject {
                    put("id", h[6]); put("workspace_id", ws); put("channel_id", channelId); put("scope_id", scopeId)
                    put("title", "[encrypted]"); put("state", req.string("state") ?: "new"); put("priority", "sand")
                    put("row_version", 1); put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z")
                    put("metadata", buildJsonObject { put("e1", e1) })
                }
                encryptedTasks.removeAll { it.string("id") == h[6] }
                encryptedTasks.add(row)
                return@synchronized json(buildJsonObject { put("task", row) }, 201)
            }
            if (sub.startsWith("/tasks/") && !sub.endsWith("/comments") && !sub.endsWith("/state")) {
                val taskId = sub.removePrefix("/tasks/")
                if (request.method == "GET") {
                    val found = encryptedTasks.firstOrNull { it.string("id") == taskId } ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                    return@synchronized json(buildJsonObject { put("task", found) })
                }
                if (request.method == "PATCH") {
                    val req = Json.parseToJsonElement(bodyText).jsonObject
                    val old = encryptedTasks.firstOrNull { it.string("id") == taskId } ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                    val e1 = req.getValue("e1").jsonObject
                    val nextVer = (old["row_version"]?.jsonPrimitive?.longOrNull ?: 1L) + 1L
                    val row = buildJsonObject {
                        put("id", taskId); put("workspace_id", ws); put("channel_id", channelId); put("scope_id", scopeId)
                        put("title", "[encrypted]"); put("state", req.string("state") ?: old.string("state") ?: "new"); put("priority", "sand")
                        put("row_version", nextVer); put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:01:00.000Z")
                        put("metadata", buildJsonObject { put("e1", e1) })
                    }
                    encryptedTasks.removeAll { it.string("id") == taskId }
                    encryptedTasks.add(row)
                    return@synchronized json(buildJsonObject { put("task", row) })
                }
            }

            // Docs
            if (sub == "/channels/$channelId/docs" && request.method == "GET") {
                return@synchronized json(buildJsonObject { put("docs", JsonArray(if (isEnc) encryptedDocs else emptyList())) })
            }
            if (sub == "/channels/$channelId/docs" && request.method == "POST") {
                val req = Json.parseToJsonElement(bodyText).jsonObject
                val e1 = req.getValue("e1").jsonObject
                val m = Json.parseToJsonElement(e1.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                val h = m[2].jsonArray.map { it.jsonPrimitive.content }
                val row = buildJsonObject {
                    put("id", h[6]); put("workspace_id", ws); put("channel_id", channelId); put("scope_id", scopeId)
                    put("storage_object_id", e1.getValue("storage_object_id"))
                    put("title", "[encrypted]"); put("row_version", 1)
                    put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:00:00.000Z")
                    put("metadata", buildJsonObject { put("e1", e1) })
                }
                encryptedDocs.removeAll { it.string("id") == h[6] }
                encryptedDocs.add(row)
                return@synchronized json(buildJsonObject { put("doc", row) }, 201)
            }
            if (sub.startsWith("/docs/") && sub.endsWith("/body") && request.method == "GET") {
                val docId = sub.removePrefix("/docs/").removeSuffix("/body")
                val doc = encryptedDocs.firstOrNull { it.string("id") == docId } ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                val objId = doc.getValue("storage_object_id").jsonPrimitive.content
                val cipherBytes = seenStorageBlobs[objId] ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                return@synchronized json(buildJsonObject {
                    put("doc", doc)
                    put("body", buildJsonObject {
                        put("object_id", objId)
                        put("encoding", "base64")
                        put("base64_data", Base64.getEncoder().encodeToString(cipherBytes))
                        put("sha256_hex", sha256(cipherBytes))
                        put("content_type", "application/octet-stream")
                    })
                })
            }
            if (sub.startsWith("/docs/") && !sub.endsWith("/comments")) {
                val docId = sub.removePrefix("/docs/")
                if (request.method == "GET") {
                    val doc = encryptedDocs.firstOrNull { it.string("id") == docId } ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                    return@synchronized json(buildJsonObject { put("doc", doc) })
                }
                if (request.method == "PATCH") {
                    val req = Json.parseToJsonElement(bodyText).jsonObject
                    val old = encryptedDocs.firstOrNull { it.string("id") == docId } ?: return@synchronized HttpResponse(404, "{}".toByteArray())
                    val e1 = req.getValue("e1").jsonObject
                    val objId = e1.getValue("storage_object_id").jsonPrimitive.content
                    val nextVer = (old["row_version"]?.jsonPrimitive?.longOrNull ?: 1L) + 1L
                    val cipherBytes = seenStorageBlobs[objId]!!
                    val row = buildJsonObject {
                        put("id", docId); put("workspace_id", ws); put("channel_id", channelId); put("scope_id", scopeId)
                        put("storage_object_id", objId); put("title", "[encrypted]"); put("row_version", nextVer)
                        put("created_at", "2026-12-13T00:00:00.000Z"); put("updated_at", "2026-12-13T00:02:00.000Z")
                        put("metadata", buildJsonObject { put("e1", e1) })
                    }
                    encryptedDocs.removeAll { it.string("id") == docId }
                    encryptedDocs.add(row)
                    return@synchronized json(buildJsonObject {
                        put("doc", row)
                        put("canonical_version", buildJsonObject { put("body_sha256_hex", sha256(cipherBytes)) })
                    })
                }
            }

            if (sub.endsWith("/comments")) return@synchronized json(buildJsonObject { put("comments", JsonArray(emptyList())) })
            if (sub.endsWith("/files")) return@synchronized json(buildJsonObject { put("files", JsonArray(emptyList())) })
            if (sub.endsWith("/file-folders")) return@synchronized json(buildJsonObject { put("folders", JsonArray(emptyList())) })
            if (sub == "/reactions") return@synchronized json(buildJsonObject { put("reactions", JsonArray(emptyList())) })
            if (sub == "/canvases") return@synchronized json(buildJsonObject { put("canvases", JsonArray(emptyList())) })
            if (sub == "/personal-wapps") return@synchronized json(buildJsonObject { put("personal_wapps", JsonArray(emptyList())) })
            if (sub == "/record-sync/priority") return@synchronized json(buildJsonObject { put("records", JsonArray(emptyList())); put("has_more", false) })
            if (sub == "/workspace-agents") return@synchronized json(buildJsonObject { put("workspace_agents", JsonArray(emptyList())) })
            if (sub.startsWith("/notifications")) return@synchronized HttpResponse(404, "{}".toByteArray())

            error("Unexpected test request: ${request.method} $path")
        }
    }

    private fun setupIdentity(): Pair<IdentityService, String> {
        val vaultFile = File(temp.newFolder("id"), "identity.vault")
        val service = IdentityService(vaultFile, MemorySecretStore())
        val state = runBlocking { service.createIdentity(TestKeys.PIN) }
        return service to state.npub!!
    }

    private fun makeRuntimes(
        catalog: LocalStore,
        pool: WorkspaceStorePool,
        identity: IdentityService,
        transport: HttpTransport,
        vaults: Map<String, E1Vault>,
    ): WorkspaceRuntimes {
        val engine = SyncEngine(maxConcurrent = 4, reservedForeground = 1)
        val noStreams = object : EventStreamTransport {
            override suspend fun open(request: HttpRequest) = throw java.io.IOException("no stream in unit test")
        }
        return WorkspaceRuntimes(catalog, pool, foreground = false) { hook ->
            RuntimeEnvironment(
                engine = engine,
                identity = identity,
                transport = transport,
                events = noStreams,
                transfers = null,
                attachmentsStaging = temp.newFolder("att-${UUID.randomUUID()}"),
                uploadsStaging = temp.newFolder("up-${UUID.randomUUID()}"),
                composerStaging = temp.newFolder("comp-${UUID.randomUUID()}"),
                profileSource = null,
                mainDispatcher = Dispatchers.Unconfined,
                discovery = hook,
                e1Runtime = { conn, ws, _ ->
                    val b = WorkspaceBoundary.of(conn, ws)
                    val v = vaults[b.id]
                    if (v != null || E1WorkspaceMode.advertisesE1(ws) || E1WorkspaceMode.isExpected(catalog, b)) {
                        E1WorkspaceMode.markExpected(catalog, b)
                        E1WorkspaceSession(b, identity, v ?: MemoryE1Vault(), transport)
                    } else null
                },
            )
        }
    }

    @Test
    fun invitePreviewSupportsDynamicOriginsAndNoHardcodedHost() {
        val secret = ByteArray(32) { 7 }
        val commitment = b64url(ByteArray(32) { 4 })
        val anchorId = "a".repeat(64)
        val manifestId = "b".repeat(64)

        val tokenWithOrigin = b64url(Json.encodeToString(listOf(
            "wm-e1-invite", "2", "https://custom-nstack.example", encryptedWsId, issuerPub, anchorId, manifestId, commitment, b64url(secret),
        )).toByteArray())
        val preview1 = previewE1Invite("https://web.example/#e1-invite=$tokenWithOrigin")
        assertEquals(encryptedWsId, preview1.workspaceId)
        assertEquals("https://custom-nstack.example", preview1.origin)
        assertTrue(preview1.isOpenCode)

        val namedWithoutOrigin = b64url(Json.encodeToString(listOf(
            "wm-e1-invite", "2", "", encryptedWsId, issuerPub, anchorId, manifestId, commitment, "",
        )).toByteArray())
        val previewUrl = previewE1Invite("https://host-from-url.example/join#e1-invite=$namedWithoutOrigin")
        assertEquals("https://host-from-url.example", previewUrl.origin)
        assertFalse(previewUrl.isOpenCode)

        val previewRaw = previewE1Invite(namedWithoutOrigin)
        assertNull(previewRaw.origin)
        val previewFallback = previewE1Invite(namedWithoutOrigin, "https://typed-host.example")
        assertEquals("https://typed-host.example", previewFallback.origin)

        // Error messages must never leak the private token/secret.
        val err = runCatching { E1Invite.parse(tokenWithOrigin, "https://wrong.example") }.exceptionOrNull()
        assertNotNull(err)
        assertFalse(err!!.message.orEmpty().contains(b64url(secret)))
    }

    @Test
    fun ordinaryAndEncryptedWorkspacesCoexistWithTransparentSqliteSyncAndWrites() = runBlocking {
        val (identity, npub) = setupIdentity()
        val actorHex = NostrKeys.publicKeyHex(npub)!!
        val gov = buildGovernance(encryptedWsId, actorHex)
        val server = FakeDualNStack(gov)

        val storeDir = temp.newFolder("store")
        val catalog = LocalStore(storeDir)
        val pool = WorkspaceStorePool(catalog, File(storeDir, "Workspaces"))
        val conn = catalog.writer.saveConnection(ConnectionRecord.create(TowerOrigin(origin), npub, null))
        val wsList = TowerAPI(TowerClient(TowerOrigin(origin), server, identity)).workspaces()
        catalog.writer.replaceWorkspaces(conn.id, wsList)
        val ordinaryWs = wsList.single { it.id == ordinaryWsId }
        val encryptedWs = wsList.single { it.id == encryptedWsId }
        val encBoundary = WorkspaceBoundary.of(conn, encryptedWs)

        // Install verified epoch-1 keys into the encrypted workspace's per-boundary vault.
        val encVault = MemoryE1Vault()
        E1WorkspaceSession(encBoundary, identity, encVault, server).use { it.install(gov.keysAtEpoch1) }

        val runtimes = makeRuntimes(catalog, pool, identity, server, mapOf(encBoundary.id to encVault))
        try {
            val ordRt = runtimes.enable(conn, ordinaryWs, force = true)
            val encRt = runtimes.enable(conn, encryptedWs, force = true)
            ordRt.awaitStarted()
            encRt.awaitStarted()
            runtimes.waitUntilIdle()

            // 1. Ordinary workspace sends plaintext normally (unchanged).
            val ordTarget = ChatTarget(conn.id, ordinaryWsId, channelId)
            ordRt.outbox.send("Ordinary hello", emptyList(), ordTarget, conn, ordinaryWs)
            runtimes.waitUntilIdle()
            assertEquals(listOf("Ordinary hello"), ordRt.store.reader.latestMessages(ordinaryWsId, channelId, 100).map { it.body })

            // 2. Encrypted workspace sends message through ordinary OutboxSender -> encrypted before network -> decrypted into SQLite.
            val encTarget = ChatTarget(conn.id, encryptedWsId, channelId)
            encRt.outbox.send("Secret chat alpha", emptyList(), encTarget, conn, encryptedWs)
            runtimes.waitUntilIdle()
            assertEquals(listOf("Secret chat alpha"), encRt.store.reader.latestMessages(encryptedWsId, channelId, 100).map { it.body })
            assertTrue(server.seenEncryptedBodies.none { it.contains("Secret chat alpha") })

            val api = encRt.sync.api(conn)
            val root = encRt.store.reader.latestMessages(encryptedWsId, channelId, 1).single()
            val threadId = requireNotNull(root.threadId)
            val sanitized = ThreadRecord(encryptedWsId, threadId, channelId, root.id, null,
                updatedAt = root.updatedAt, raw = buildJsonObject { put("metadata", buildJsonObject { put("e1_sanitized", true) }) })
            encRt.store.writer.upsertThreads(encryptedWsId, listOf(sanitized))
            assertEquals(root.body, encRt.store.reader.thread(encryptedWsId, threadId)?.title)
            val delayed = root.copy(body = "old notice", raw = buildJsonObject {
                put("metadata", buildJsonObject { put("e1_rev", buildJsonObject { put("state", "missing_key") }) })
            })
            encRt.store.writer.upsertMessages(listOf(delayed))
            assertNull(encRt.store.reader.thread(encryptedWsId, threadId)?.title)
            encRt.sync.applyEvents(listOf(TowerEvent(1, "1", encryptedWsId, "message", root.id, "updated",
                channelId = channelId, entityRowVersion = root.rowVersion)), conn, encryptedWs)
            assertEquals(root.body, encRt.store.reader.message(encryptedWsId, root.id)?.body)
            assertEquals(root.body, encRt.store.reader.thread(encryptedWsId, threadId)?.title)
            val wire = server.encryptedMessages.single()
            val old = LocalStore(temp.newFolder("old-projection"))
            try {
                old.writer.upsertMessages(listOf(MessageRecord.parse(wire)))
                old.writer.upsertThreads(encryptedWsId, listOf(sanitized.copy(title = "host preview", raw = JsonObject(emptyMap()))))
                old.prepareEncryptedProjection(encryptedWsId)
                assertNull(old.reader.thread(encryptedWsId, threadId)?.title)
                val repaired = requireNotNull(old.reader.message(encryptedWsId, root.id))
                assertEquals("", repaired.body)
                assertNull(repaired.raw.obj("metadata")?.obj("e1"))
                old.writer.upsertMessages(listOf(root))
                old.prepareEncryptedProjection(encryptedWsId)
                assertEquals(root.body, old.reader.message(encryptedWsId, root.id)?.body)
            } finally { old.close() }
            assertTrue(runCatching { encRt.store.writer.upsertMessages(listOf(MessageRecord.parse(wire))) }.isFailure)
            encRt.store.writer.markAccessRemoved(encryptedWsId, AccessTarget.Message(root.id))
            assertNull(encRt.store.reader.thread(encryptedWsId, threadId)?.title)
            encRt.store.writer.upsertThreads(encryptedWsId, listOf(sanitized))
            assertNull(encRt.store.reader.thread(encryptedWsId, threadId)?.title)
            encRt.store.writer.upsertMessages(listOf(root))
            assertEquals(root.body, encRt.store.reader.thread(encryptedWsId, threadId)?.title)
            val inherited = UUID.randomUUID().toString()
            server.encryptedMessages[0] = JsonObject((wire - "thread_source_message_id") + mapOf(
                "thread_id" to JsonPrimitive(inherited), "owning_thread_id" to JsonPrimitive(threadId),
                "effective_thread_id" to JsonPrimitive(inherited)))
            val page = api.messagesPage(encryptedWsId, encryptedWs.appNpub, channelId, inherited, null, effectiveTranscript = true)
            assertEquals(root.body, page.messages.single().body)
            assertTrue(page.messages.single().inherited)
            encRt.store.writer.upsertEffectiveThreadPage(encryptedWsId, channelId, inherited, page.messages)
            server.encryptedMessages[0] = wire
            E1WorkspaceSession(encBoundary, identity, MemoryE1Vault(), server).use { waiting ->
                val transport = E1WorkspaceTransport(server, encBoundary, waiting, encRt.store)
                val cold = TowerAPI(TowerClient(TowerOrigin(origin), transport, identity))
                val failure = runCatching { cold.message(encryptedWsId, encryptedWs.appNpub, root.id) }.exceptionOrNull()
                assertTrue(failure.toString(), failure is java.io.IOException)
                assertEquals(root.body, encRt.store.reader.message(encryptedWsId, root.id)?.body)
            }

            // 3. Offline queue + epoch rotation + reconnect: re-seals under epoch 2 keeping same record/thread ids!
            server.offline = true
            encRt.outbox.send("Secret offline post 1", emptyList(), encTarget, conn, encryptedWs)
            encRt.outbox.send("Secret offline post 2", emptyList(), encTarget, conn, encryptedWs)
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline && encRt.store.reader.outbox(conn.id, npub).none { it.state == OutboxState.RETRYING }) {
                kotlinx.coroutines.delay(25)
            }
            assertEquals(2, encRt.store.reader.outbox(conn.id, npub).size)
            assertTrue(encRt.store.reader.outbox(conn.id, npub).any { it.request != null })

            server.rotated = true
            server.offline = false
            encRt.outbox.kick(conn, force = true)
            runtimes.waitUntilIdle()
            assertEquals(0, encRt.store.reader.outbox(conn.id, npub).size)

            // 4. Multi-page catchUpChannel + malicious unsigned message quarantine + thread sanitization.
            server.injectUnsignedMessage = true
            encRt.sync.catchUpChannel(conn, encryptedWs, channelId, SyncPriority.USER, force = true)
            runtimes.waitUntilIdle()
            val storedMsgs = encRt.store.reader.latestMessages(encryptedWsId, channelId, 100)
            assertEquals(4, storedMsgs.size)
            assertTrue(storedMsgs.any { it.body == "Secret chat alpha" })
            assertTrue(storedMsgs.any { it.body == "Secret offline post 1" })
            assertTrue(storedMsgs.any { it.body == "Secret offline post 2" })
            val quarantined = storedMsgs.single { it.id == "99999999-9999-4999-8999-999999999999" }
            assertEquals(E1WorkspaceTransport.NOTICE_UNVERIFIED_MESSAGE, quarantined.body)
            assertFalse(quarantined.body.contains("MALICIOUS"))
            val storedThread = encRt.store.reader.thread(encryptedWsId, "77777777-7777-4777-8777-777777777777")
            assertTrue(storedThread == null || (storedThread.title?.contains("UNTRUSTED") != true && storedThread.latest?.contains("UNTRUSTED") != true))

            // 5. Task create, edit, and state change (via E1 PATCH, never clear /state!).
            val createdWrite = encRt.writes.submit(WriteIntent(WriteKind.TASK_CREATE, null, buildJsonObject {
                put("channel_id", channelId); put("title", "Secret task"); put("description", "Private details"); put("priority", "rock"); put("state", "new")
            }), conn, encryptedWs)
            runtimes.waitUntilIdle()
            val storedTask = encRt.store.reader.task(encryptedWsId, createdWrite.id)!!
            assertEquals("Secret task", storedTask.title)
            assertEquals("Private details", storedTask.description)
            assertEquals("rock", storedTask.priority)
            val tree = TowerTaskRelationshipsReader(api, encryptedWsId, encryptedWs.appNpub).page(storedTask.id, null)
            for (task in tree.tasks + tree.task) {
                assertEquals(storedTask.title, task.string("title"))
                assertNull(task.obj("metadata")?.obj("e1"))
            }

            encRt.writes.submit(WriteIntent(WriteKind.TASK_PATCH, storedTask.id, buildJsonObject {
                put("patch", buildJsonObject { put("title", "Updated secret task") })
                put("base", buildJsonObject { put("title", "Secret task") })
                put("base_row_version", storedTask.rowVersion)
            }), conn, encryptedWs)
            runtimes.waitUntilIdle()
            assertEquals("Updated secret task", encRt.store.reader.task(encryptedWsId, storedTask.id)!!.title)

            encRt.writes.submit(WriteIntent(WriteKind.TASK_STATE, storedTask.id, buildJsonObject { put("state", "done") }), conn, encryptedWs)
            runtimes.waitUntilIdle()
            assertEquals("done", encRt.store.reader.task(encryptedWsId, storedTask.id)!!.state)
            assertTrue(server.seenRequests.none { it.second.contains("/tasks/") && it.second.endsWith("/state") })

            // 6. Document create + S3 ciphertext upload + title & body decryption into SQLite + DocumentSaver edit.
            val stagedName = "doc-stage-1"
            val docBytes = DocumentBody.newDocument("Secret document paragraph").bytes
            File(encRt.writes.staging, stagedName).writeBytes(docBytes)
            val docWrite = encRt.writes.submit(WriteIntent(WriteKind.DOC_CREATE, null, buildJsonObject {
                put("channel_id", channelId); put("staged", stagedName); put("title", "Top Secret Plan")
                put("content_type", "application/vnd.wingman.document+json"); put("file_name", "plan.json")
            }), conn, encryptedWs)
            runtimes.waitUntilIdle()
            val storedDoc = encRt.store.reader.doc(encryptedWsId, docWrite.id)!!
            assertEquals("Top Secret Plan", storedDoc.title)
            val storedBody = encRt.store.reader.docBody(encryptedWsId, storedDoc.id)!!
            assertTrue(DocumentBody(storedBody.bytes, storedBody.contentType).markdown.contains("Secret document paragraph"))
            // Verify S3 blob has ZERO plaintext!
            for (blob in server.seenStorageBlobs.values) {
                val asText = blob.decodeToString()
                assertFalse(asText.contains("Top Secret Plan"))
                assertFalse(asText.contains("Secret document paragraph"))
                assertTrue(blob.copyOfRange(0, 8).contentEquals("NSTKE1B!".toByteArray()))
            }

            // Edit the doc using ordinary DocumentSaveRunner!
            val updatedBodyBytes = DocumentBody.newDocument("Edited secret paragraph").bytes
            val draft = DocDraft(
                conn.id, encryptedWsId, storedDoc.id, "Renamed Secret Plan", updatedBodyBytes,
                storedBody.contentType, storedDoc.rowVersion.toInt(), storedBody.sha256, storedBody.storageObjectId,
                DocDraft.State.EDITING,
            )
            val saveResult = encRt.documents.save(draft, conn, encryptedWs)
            assertTrue("Expected Saved, got $saveResult", saveResult is DocSaveResult.Saved)
            assertEquals("Renamed Secret Plan", encRt.store.reader.doc(encryptedWsId, storedDoc.id)!!.title)
            assertTrue(DocumentBody(encRt.store.reader.docBody(encryptedWsId, storedDoc.id)!!.bytes, null).markdown.contains("Edited secret paragraph"))
            assertTrue(server.seenEncryptedBodies.none { it.contains("Secret") || it.contains("Private details") || it.contains("Top Secret Plan") || it.contains("Renamed Secret Plan") })

            // 7b. Verify every unsupported read family returns valid empty typed schema with ZERO SyncEngine errors & ZERO hot retries.
            val encApi = encRt.sync.api(conn)
            assertTrue(encApi.canvases(encryptedWsId, appNpub).isEmpty())
            assertTrue(encApi.channelFiles(encryptedWsId, appNpub, channelId).items.isEmpty())
            assertTrue(encApi.channelFolders(encryptedWsId, appNpub, channelId).items.isEmpty())
            assertTrue(encApi.taskComments(encryptedWsId, appNpub, storedTask.id).isEmpty())
            assertTrue(encApi.docComments(encryptedWsId, appNpub, storedDoc.id).isEmpty())
            assertTrue(encApi.reactions(encryptedWsId, appNpub, "message", storedMsgs.first().id).isEmpty())
            assertTrue(encApi.personalWapps(encryptedWsId, appNpub).items.isEmpty())
            assertTrue(encApi.workspaceAgents(encryptedWsId, appNpub).isEmpty())
            assertTrue(encApi.agentActivities(encryptedWsId, appNpub, channelId).isEmpty())
            assertTrue(encApi.contextComponents(encryptedWsId, appNpub, scopeId).isEmpty())
            assertTrue(encApi.contextReferences(encryptedWsId, appNpub, scopeId, scopeId).isEmpty())
            assertTrue(encApi.personalPins(encryptedWsId, appNpub).pins.isEmpty())
            assertTrue("Expected zero SyncEngine errors on encrypted runtime, got ${encRt.engine.snapshot().errors}", encRt.engine.snapshot().errors.isEmpty())
            assertTrue("Expected zero scheduled retries on encrypted runtime, got ${encRt.engine.snapshot().scheduled}", encRt.engine.snapshot().scheduled.isEmpty())

            // 7. Unsupported writes fail closed BEFORE network.
            val beforeCount = server.seenRequests.size
            assertTrue(runCatching {
                encRt.writes.submit(WriteIntent(WriteKind.TASK_COMMENT, storedTask.id, buildJsonObject { put("body", "nope") }), conn, encryptedWs)
            }.exceptionOrNull() is E1WriteRefused)
            assertTrue(runCatching {
                encRt.writes.submit(WriteIntent(WriteKind.REACTION_ADD, storedMsgs.first().id, buildJsonObject { put("target_type", "message"); put("emoji", "thumbs_up") }), conn, encryptedWs)
            }.exceptionOrNull() is E1WriteRefused)
            assertTrue(runCatching {
                encRt.writes.submit(WriteIntent(WriteKind.TASK_ASSIGN, storedTask.id, buildJsonObject { put("assigned_to_npub", npub); put("base_row_version", 1) }), conn, encryptedWs)
            }.exceptionOrNull() is E1WriteRefused)
            assertTrue(runCatching {
                encRt.outbox.send("Hey @bot", listOf(Mention(MentionType.AGENT, npub, "Bot")), encTarget, conn, encryptedWs)
            }.exceptionOrNull() is E1WriteRefused)
            assertTrue(runCatching {
                encRt.directTransport.send(HttpRequest("POST", "$origin/api/v4/flightdeck-pg/workspaces/$encryptedWsId/channels/$channelId/files", body = """{"display_name":"leak.txt"}""".toByteArray()))
            }.exceptionOrNull() is E1WriteRefused)
            assertEquals(beforeCount, server.seenRequests.size)
        } finally {
            runtimes.close()
        }
    }

    @Test
    fun legacy165UpgradePreservesKeysAndPendingEditsIntoOrdinarySqlite() = runBlocking {
        val (identity, npub) = setupIdentity()
        val actorHex = NostrKeys.publicKeyHex(npub)!!
        val gov = buildGovernance(encryptedWsId, actorHex)
        val server = FakeDualNStack(gov)

        // Create build-165 vault plaintext and 3 pending files in 165 outbox directory.
        val legacyBase = temp.newFolder("legacy-e1")
        val legacyBoundary = listOf(origin, actorHex, appNpub)
        val legacyVaultJson = buildJsonObject {
            put("boundary", Json.encodeToJsonElement(legacyBoundary))
            put("policy", gov.policy1Event.toJsonObject())
            put("ids", Json.encodeToJsonElement(gov.keysAtEpoch1.keyIds))
            put("keys", Json.encodeToJsonElement(mapOf(1L to b64url(gov.epoch1Key))))
        }.toString().toByteArray()

        val rootHash = sha256(Json.encodeToString(legacyBoundary).toByteArray())
        val legacyOutbox = File(File(File(legacyBase, rootHash), encryptedWsId), "outbox").apply { mkdirs() }

        suspend fun writeLegacyPending(family: String, recordId: String, plainPayload: JsonObject, threadMode: String = "none", threadId: String = "") {
            val rev = E1Revision(encryptedWsId, family, recordId, UUID.randomUUID().toString(), actorHex, channelId, scopeId, threadId, threadMode)
            val (ev, bytes) = rev.seal(gov.keysAtEpoch1, plainPayload.toString().toByteArray(), identity)
            val entry = buildJsonObject {
                put("m_event", ev.toJsonObject())
                put("container_b64url", b64url(bytes))
            }
            File(legacyOutbox, ev.id).writeText(entry.toString())
        }

        val msgId = UUID.randomUUID().toString()
        val thId = UUID.randomUUID().toString()
        writeLegacyPending("message", msgId, buildJsonObject {
            put("v", 1); put("family", "message"); put("body", "Legacy 165 offline message"); put("thread_title", ""); put("mentions", JsonArray(emptyList())); put("metadata", JsonObject(emptyMap()))
        }, threadMode = "root", threadId = thId)

        val taskId = UUID.randomUUID().toString()
        writeLegacyPending("task", taskId, buildJsonObject {
            put("v", 1); put("family", "task"); put("title", "Legacy 165 task"); put("description", "From build 165"); put("priority", "pebble"); put("mentions", JsonArray(emptyList())); put("metadata", JsonObject(emptyMap()))
        })

        val docId = UUID.randomUUID().toString()
        writeLegacyPending("document", docId, buildJsonObject {
            put("v", 1); put("family", "document"); put("title", "Legacy 165 doc"); put("body", DocumentBody.newDocument("Legacy 165 body").bytes.decodeToString()); put("mentions", JsonArray(emptyList())); put("metadata", JsonObject(emptyMap()))
        })

        // Run upgrade migration into ordinary catalog + SQLite partition!
        val migrated = E1LegacyUpgrade.parseLegacyVault(legacyVaultJson, actorHex, legacyBase)
        assertEquals(encryptedWsId, migrated.workspaceId)
        assertEquals(origin, migrated.origin)
        assertEquals(appNpub, migrated.appNpub)

        val storeDir = temp.newFolder("migrated-store")
        val catalog = LocalStore(storeDir)
        val pool = WorkspaceStorePool(catalog, File(storeDir, "Workspaces"))
        val conn = catalog.writer.saveConnection(ConnectionRecord.create(TowerOrigin(origin), npub, null))
        val ws = TowerAPI(TowerClient(TowerOrigin(origin), server, identity)).workspaces().single { it.id == encryptedWsId }
        catalog.writer.replaceWorkspaces(conn.id, listOf(ws))
        val boundary = WorkspaceBoundary.of(conn, ws)
        val partition = pool.store(conn, ws)

        val importedCount = E1LegacyUpgrade.importPendingEdits(migrated.legacyOutboxDir, conn, boundary, actorHex, migrated.keys, partition)
        assertEquals(3, importedCount)
        assertEquals(0, migrated.legacyOutboxDir.listFiles().orEmpty().size)

        val newVault = MemoryE1Vault()
        E1WorkspaceSession(boundary, identity, newVault, server).use { it.install(migrated.keys) }
        val runtimes = makeRuntimes(catalog, pool, identity, server, mapOf(boundary.id to newVault))
        try {
            val rt = runtimes.enable(conn, ws, force = true)
            rt.awaitStarted()
            runtimes.waitUntilIdle()

            // Verify all 3 migrated edits drained automatically to server and appear decrypted in ordinary SQLite!
            assertEquals(0, rt.store.reader.outbox(conn.id, npub).size)
            assertEquals(0, rt.store.reader.writes(conn.id, npub).size)
            assertEquals("Legacy 165 offline message", rt.store.reader.message(encryptedWsId, msgId)!!.body)
            assertEquals("Legacy 165 task", rt.store.reader.task(encryptedWsId, taskId)!!.title)
            assertEquals("Legacy 165 doc", rt.store.reader.doc(encryptedWsId, docId)!!.title)
            assertTrue(DocumentBody(rt.store.reader.docBody(encryptedWsId, docId)!!.bytes, null).markdown.contains("Legacy 165 body"))
        } finally {
            runtimes.close()
        }
    }
}
