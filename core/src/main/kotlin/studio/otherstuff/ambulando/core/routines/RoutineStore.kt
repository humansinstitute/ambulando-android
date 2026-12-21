package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.StoreTable
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.string

/**
 * Local-first SQLite cache for Routines inside the active workspace's isolated partition DB.
 *
 * Writes emit [StoreTable.ROUTINES] scoped to [workspaceId] so Compose screens observing
 * `ScreenInvalidation.routines(workspaceId)` draw cached routines, devices, history, and drafts
 * on frame 1 without waiting for network, while never waking unrelated screens.
 */
object RoutineStore {
    private fun libraryKey(connectionId: String, workspaceId: String, appNpub: String): String =
        "routines:library:$connectionId:${workspaceId.lowercase()}:$appNpub"

    private fun draftKey(connectionId: String, workspaceId: String, appNpub: String): String =
        "routines:builder-draft:$connectionId:${workspaceId.lowercase()}:$appNpub"

    suspend fun saveLibrary(
        store: LocalStore,
        connectionId: String,
        workspaceId: String,
        appNpub: String,
        library: RoutineLibrary,
    ) {
        val tablesObj = JsonObject(library.rawTables.mapValues { (_, rows) -> JsonArray(rows) })
        val devicesArr = JsonArray(
            library.devices.map { d ->
                JsonObject(
                    linkedMapOf(
                        "binding_id" to JsonPrimitive(d.id),
                        "device_suite" to JsonPrimitive("nostr-v1"),
                        "executor_id" to JsonPrimitive(d.id),
                        "group_ids" to JsonArray(d.groups.sorted().map { JsonPrimitive(it) }),
                        "last_seen_at" to (d.lastSeenAt?.let { JsonPrimitive(it) } ?: JsonNull),
                        "name" to JsonPrimitive(d.name),
                        "public_key" to JsonPrimitive(studio.otherstuff.ambulando.core.nostr.NostrKeys.publicKeyHex(d.npub) ?: ""),
                        "revoked" to JsonPrimitive(d.revoked),
                        "signer_npub" to JsonPrimitive(d.npub),
                        "status" to (d.status?.let { JsonPrimitive(it) } ?: JsonNull),
                        "verified_fingerprint" to JsonPrimitive(d.fingerprint),
                    ),
                )
            },
        )
        // Ledger items are cached exactly as Tower returned them and re-verified by the same parser on load.
        val historyObj = JsonObject(
            library.ledgerHistory.mapValues { (_, page) ->
                JsonObject(
                    linkedMapOf(
                        "channel_id" to JsonPrimitive(page.channelId),
                        "items" to JsonArray(page.items.mapNotNull { it.raw }),
                        "next_cursor" to (page.nextCursor?.let { JsonPrimitive(it) } ?: JsonNull),
                    ),
                )
            },
        )
        val headsObj = JsonObject(library.assignmentHeads.mapValues { (_, head) -> head?.raw ?: JsonNull })
        val snapshot = JsonObject(
            linkedMapOf(
                "assignment_heads" to headsObj,
                "devices" to devicesArr,
                "history" to historyObj,
                "tables" to tablesObj,
                "viewer_actor_id" to (library.viewerActorId?.let { JsonPrimitive(it) } ?: JsonNull),
                "workspace_id" to JsonPrimitive(workspaceId),
            ),
        )
        writeRoutineState(store, workspaceId, libraryKey(connectionId, workspaceId, appNpub), snapshot.toString())
    }

    suspend fun replaceHistory(store: LocalStore, connectionId: String, workspaceId: String, appNpub: String, page: RoutineHistoryPage) {
        val key = libraryKey(connectionId, workspaceId, appNpub)
        store.writer.write {
            val raw = db.textValue("SELECT value FROM app_state WHERE key = ?", key) ?: return@write
            val snapshot = TowerJson.parseToJsonElement(raw).jsonObject
            val history = snapshot["history"] as? JsonObject ?: return@write
            if (page.channelId !in history) return@write
            val entry = JsonObject(mapOf(
                "channel_id" to JsonPrimitive(page.channelId),
                "items" to JsonArray(page.items.mapNotNull { it.raw }),
                "next_cursor" to (page.nextCursor?.let { JsonPrimitive(it) } ?: JsonNull),
            ))
            val updated = JsonObject(snapshot + ("history" to JsonObject(history + (page.channelId to entry))))
            db.run("UPDATE app_state SET value = ? WHERE key = ?", updated.toString(), key)
            emit(StoreTable.ROUTINES, workspaceId)
        }
    }

    /** Keep the confirmed archive visible to local readers even if the next refresh fails. */
    suspend fun recordArchive(store: LocalStore, connectionId: String, workspaceId: String, appNpub: String, routine: RoutineRecord) {
        val key = libraryKey(connectionId, workspaceId, appNpub)
        val raw = store.reader.state(key) ?: return
        val snapshot = TowerJson.parseToJsonElement(raw).jsonObject
        if (snapshot.string("workspace_id") != workspaceId) return
        val tables = snapshot["tables"] as? JsonObject ?: return
        val rows = tables["routines"] as? JsonArray ?: return
        val updated = JsonArray(rows.map { element ->
            val row = element.jsonObject
            if (row.string("id") == routine.id && row.string("container_id") == routine.channelId) {
                JsonObject(row + ("state" to JsonPrimitive("archived")))
            } else element
        })
        val next = JsonObject(snapshot + ("tables" to JsonObject(tables + ("routines" to updated))))
        store.writer.write {
            // Never overwrite a newer snapshot that arrived while decoding this one.
            db.run("UPDATE app_state SET value = ? WHERE key = ? AND value = ?", next.toString(), key, raw)
            emit(StoreTable.ROUTINES, workspaceId)
        }
    }

    suspend fun loadLibrary(
        store: LocalStore,
        connectionId: String,
        workspaceId: String,
        appNpub: String,
    ): RoutineLibrary? {
        val raw = store.reader.state(libraryKey(connectionId, workspaceId, appNpub))?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val root = TowerJson.parseToJsonElement(raw).jsonObject
            if (root.string("workspace_id") != workspaceId) return null
            val viewerActorId = root.string("viewer_actor_id")
            val rawTables = (root["tables"] as? JsonObject)?.mapValues { (_, arr) ->
                arr.jsonArray.map { it.jsonObject }
            }.orEmpty()
            val devices = (root["devices"] as? JsonArray)?.mapNotNull { el ->
                runCatching {
                    val obj = el.jsonObject
                    WorkspaceRoutineDevice.parse(obj).copy(
                        lastSeenAt = obj.string("last_seen_at"),
                        status = obj.string("status"),
                    )
                }.getOrNull()
            }.orEmpty()
            val history = (root["history"] as? JsonObject)?.mapValues { (channelId, pageEl) ->
                val pageObj = pageEl.jsonObject
                val items = (pageObj["items"] as? JsonArray)?.mapNotNull { itemEl ->
                    runCatching { parseLedgerHistoryItem(workspaceId, appNpub, channelId, itemEl.jsonObject) }.getOrNull()
                }.orEmpty()
                RoutineHistoryPage(channelId, items, pageObj.string("next_cursor"))
            }.orEmpty()
            val routineChannels = rawTables["routines"].orEmpty().associate { (it.string("id") ?: "") to (it.string("container_id") ?: "") }
            val heads = linkedMapOf<String, RoutineAssignmentHead?>()
            (root["assignment_heads"] as? JsonObject)?.forEach { (routineId, head) ->
                val channelId = routineChannels[routineId] ?: return@forEach
                runCatching { RoutineAssignmentHead.parse(head, channelId, routineId) }.onSuccess { heads[routineId] = it }
            }
            RoutineLibrary.build(workspaceId, rawTables, viewerActorId, devices, history, heads)
        }.getOrNull()
    }

    suspend fun clear(store: LocalStore, connectionId: String, workspaceId: String, appNpub: String) {
        writeRoutineState(store, workspaceId, libraryKey(connectionId, workspaceId, appNpub), null)
    }

    suspend fun saveBuilderDraft(
        store: LocalStore,
        connectionId: String,
        workspaceId: String,
        appNpub: String,
        draft: RoutineDraft?,
    ) {
        val key = draftKey(connectionId, workspaceId, appNpub)
        if (draft == null) {
            writeRoutineState(store, workspaceId, key, null)
            return
        }
        val obj = encodeBuilderDraft(draft)
        writeRoutineState(store, workspaceId, key, obj.toString())
    }

    suspend fun loadBuilderDraft(
        store: LocalStore,
        connectionId: String,
        workspaceId: String,
        appNpub: String,
    ): RoutineDraft? {
        val raw = store.reader.state(draftKey(connectionId, workspaceId, appNpub))?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { decodeBuilderDraft(TowerJson.parseToJsonElement(raw).jsonObject) }.getOrNull()
    }

    private suspend fun writeRoutineState(store: LocalStore, workspaceId: String, key: String, value: String?) {
        store.writer.write {
            if (value != null) {
                db.run("INSERT INTO app_state(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", key, value)
            } else {
                db.run("DELETE FROM app_state WHERE key = ?", key)
            }
            emit(StoreTable.ROUTINES, workspaceId)
        }
    }

    private fun encodeBuilderDraft(draft: RoutineDraft): JsonObject = JsonObject(
        linkedMapOf(
            "base" to (draft.base?.let { b ->
                JsonObject(
                    linkedMapOf(
                        "routine_id" to JsonPrimitive(b.routineId),
                        "original_channel" to (b.originalChannel?.let { JsonPrimitive(it) } ?: JsonNull),
                        "routine_row_version" to (b.routineRowVersion?.let { JsonPrimitive(it) } ?: JsonNull),
                        "version_id" to JsonPrimitive(b.versionId),
                        "version_no" to JsonPrimitive(b.versionNo),
                    ),
                )
            } ?: JsonNull),
            "channel_id" to JsonPrimitive(draft.channelId),
            "device_id" to JsonPrimitive(draft.deviceId),
            "extra_triggers" to JsonArray(
                draft.extraTriggers.map { t ->
                    JsonObject(
                        linkedMapOf(
                            "config_json" to JsonPrimitive(t.configJson),
                            "kind" to JsonPrimitive(t.kind),
                            "trigger_key" to JsonPrimitive(t.triggerKey),
                        ),
                    )
                },
            ),
            "inputs" to JsonArray(draft.inputs.map { JsonPrimitive(it) }),
            "manual_trigger_config" to JsonObject(draft.manualTriggerConfig),
            "max_concurrent_runs" to JsonPrimitive(draft.maxConcurrentRuns),
            "missed_schedule" to JsonPrimitive(draft.missedSchedule),
            "name" to JsonPrimitive(draft.name),
            "outputs" to JsonObject(draft.outputs.mapValues { (_, v) -> JsonPrimitive(v) }),
            "schedule" to (draft.schedule?.toConfigJsonObject() ?: JsonNull),
            "steps" to JsonArray(
                draft.steps.map { s ->
                    JsonObject(
                        linkedMapOf(
                            "agent_npub" to JsonPrimitive(s.agentNpub),
                            "dependencies" to JsonArray(s.dependencies.map { JsonPrimitive(it) }),
                            "expected_data" to (s.expectedData?.toJsonObject() ?: JsonNull),
                            "function_source" to JsonPrimitive(s.functionSource),
                            "inputs" to JsonObject(s.inputs.mapValues { (_, v) -> JsonPrimitive(v) }),
                            "key" to JsonPrimitive(s.key),
                            "kind" to JsonPrimitive(s.kind),
                            "permissions" to JsonArray(s.permissions.map { JsonPrimitive(it) }),
                            "prompt" to JsonPrimitive(s.prompt),
                            "title" to JsonPrimitive(s.title),
                            "unknown_config" to JsonObject(s.unknownConfigFields),
                        ),
                    )
                },
            ),
            "summary" to JsonPrimitive(draft.summary),
        ),
    )

    private fun decodeBuilderDraft(o: JsonObject): RoutineDraft {
        val base = (o["base"] as? JsonObject)?.let { b ->
            RoutineDraftBase(
                originalChannel = b.string("original_channel"),
                routineId = b.string("routine_id") ?: return@let null,
                versionId = b.string("version_id") ?: return@let null,
                versionNo = studio.otherstuff.ambulando.core.transport.flexibleLong(b["version_no"])?.toInt() ?: 1,
                routineRowVersion = studio.otherstuff.ambulando.core.transport.flexibleLong(b["routine_row_version"]),
            )
        }
        val schedule = (o["schedule"] as? JsonObject)?.let { s ->
            val known = setOf("hour", "minute", "missed", "runs", "timezone", "weekdays")
            RoutineSchedule(
                hour = studio.otherstuff.ambulando.core.transport.flexibleLong(s["hour"])?.toInt() ?: 6,
                minute = studio.otherstuff.ambulando.core.transport.flexibleLong(s["minute"])?.toInt() ?: 0,
                timezone = s.string("timezone") ?: RoutineSchedule.defaultTimezone(),
                weekdays = (s["weekdays"] as? JsonArray)?.mapNotNull { studio.otherstuff.ambulando.core.transport.flexibleLong(it)?.toInt() }
                    ?: RoutineSchedule.ALL_WEEKDAYS,
                missed = s.string("missed") ?: RoutineMissedPolicy.CATCH_UP_ONCE,
                runs = studio.otherstuff.ambulando.core.transport.flexibleLong(s["runs"])?.toInt() ?: 1,
                unknownFields = s.entries.filter { it.key !in known }.associate { it.key to it.value },
            )
        }
        val steps = (o["steps"] as? JsonArray)?.map { el ->
            val s = el.jsonObject
            RoutineStepDraft(
                key = s.string("key") ?: "",
                title = s.string("title") ?: "",
                kind = s.string("kind") ?: RoutineStepKind.AGENT,
                agentNpub = s.string("agent_npub") ?: "",
                prompt = s.string("prompt") ?: "",
                dependencies = (s["dependencies"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
                inputs = (s["inputs"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }?.toMap().orEmpty(),
                permissions = (s["permissions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
                functionSource = s.string("function_source") ?: "",
                expectedData = (s["expected_data"] as? JsonObject)?.let(RoutineExpectedDataSpec::fromJsonObject),
                unknownConfigFields = (s["unknown_config"] as? JsonObject)?.toMap().orEmpty(),
            )
        }.orEmpty()
        val extraTriggers = (o["extra_triggers"] as? JsonArray)?.map { el ->
            val t = el.jsonObject
            RoutineTriggerDraft(
                triggerKey = t.string("trigger_key") ?: "",
                kind = t.string("kind") ?: "",
                configJson = t.string("config_json") ?: "{}",
            )
        }.orEmpty()
        return RoutineDraft(
            base = base,
            channelId = o.string("channel_id") ?: "",
            name = o.string("name") ?: "",
            summary = o.string("summary") ?: "",
            deviceId = o.string("device_id") ?: "",
            inputs = (o["inputs"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
            outputs = (o["outputs"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }?.toMap().orEmpty(),
            steps = steps,
            schedule = schedule,
            extraTriggers = extraTriggers,
            manualTriggerConfig = (o["manual_trigger_config"] as? JsonObject)?.toMap().orEmpty(),
            maxConcurrentRuns = studio.otherstuff.ambulando.core.transport.flexibleLong(o["max_concurrent_runs"])?.toInt() ?: 1,
            missedSchedule = o.string("missed_schedule") ?: RoutineMissedPolicy.CATCH_UP_ONCE,
        )
    }
}
