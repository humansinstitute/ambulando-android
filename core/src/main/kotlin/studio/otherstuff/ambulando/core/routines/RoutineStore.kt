package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
        val historyObj = JsonObject(
            library.ledgerHistory.mapValues { (_, page) ->
                JsonObject(
                    linkedMapOf(
                        "channel_id" to JsonPrimitive(page.channelId),
                        "items" to JsonArray(
                            page.items.map { item ->
                                JsonObject(
                                    linkedMapOf(
                                        "channel_id" to JsonPrimitive(item.channelId),
                                        "claim_id" to (item.claimId?.let { JsonPrimitive(it) } ?: JsonNull),
                                        "completion_id" to (item.completionId?.let { JsonPrimitive(it) } ?: JsonNull),
                                        "decision_id" to (item.decisionId?.let { JsonPrimitive(it) } ?: JsonNull),
                                        "error" to (item.error?.let { JsonPrimitive(it) } ?: JsonNull),
                                        "occurrence_id" to JsonPrimitive(item.occurrenceId),
                                        "parent_occurrence_id" to (item.parentOccurrenceId?.let { JsonPrimitive(it) } ?: JsonNull),
                                        "recorded_at" to JsonPrimitive(item.recordedAt),
                                        "routine_id" to JsonPrimitive(item.routineId),
                                        "state" to JsonPrimitive(item.state),
                                        "steps" to JsonArray(
                                            item.steps.map { step ->
                                                JsonObject(
                                                    linkedMapOf(
                                                        "attempt" to JsonPrimitive(step.attempt),
                                                        "data_json" to (step.dataJson?.let { JsonPrimitive(it) } ?: JsonNull),
                                                        "error" to (step.error?.let { JsonPrimitive(it) } ?: JsonNull),
                                                        "finished_at" to (step.finishedAt?.let { JsonPrimitive(it) } ?: JsonNull),
                                                        "id" to JsonPrimitive(step.id),
                                                        "result" to JsonPrimitive(step.result),
                                                        "run_id" to JsonPrimitive(step.runId),
                                                        "started_at" to JsonPrimitive(step.startedAt),
                                                        "state" to JsonPrimitive(step.state),
                                                        "step_key" to JsonPrimitive(step.stepKey),
                                                    ),
                                                )
                                            },
                                        ),
                                        "trigger_kind" to JsonPrimitive(item.triggerKind),
                                        "version_id" to JsonPrimitive(item.versionId),
                                    ),
                                )
                            },
                        ),
                        "next_cursor" to (page.nextCursor?.let { JsonPrimitive(it) } ?: JsonNull),
                    ),
                )
            },
        )
        val snapshot = JsonObject(
            linkedMapOf(
                "devices" to devicesArr,
                "history" to historyObj,
                "tables" to tablesObj,
                "viewer_actor_id" to (library.viewerActorId?.let { JsonPrimitive(it) } ?: JsonNull),
                "workspace_id" to JsonPrimitive(workspaceId),
            ),
        )
        writeRoutineState(store, workspaceId, libraryKey(connectionId, workspaceId, appNpub), snapshot.toString())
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
                val items = (pageObj["items"] as? JsonArray)?.map { itemEl ->
                    val o = itemEl.jsonObject
                    val steps = (o["steps"] as? JsonArray)?.map { sEl ->
                        val s = sEl.jsonObject
                        RoutineStepResultRecord(
                            id = s.string("id") ?: "",
                            runId = s.string("run_id") ?: "",
                            stepKey = s.string("step_key") ?: "",
                            attempt = studio.otherstuff.ambulando.core.transport.flexibleLong(s["attempt"])?.toInt() ?: 1,
                            state = s.string("state") ?: "completed",
                            result = s.string("result") ?: "",
                            dataJson = s.string("data_json"),
                            error = s.string("error"),
                            startedAt = s.string("started_at") ?: "",
                            finishedAt = s.string("finished_at"),
                        )
                    }.orEmpty()
                    RoutineLedgerHistoryItem(
                        occurrenceId = o.string("occurrence_id") ?: "",
                        channelId = o.string("channel_id") ?: channelId,
                        routineId = o.string("routine_id") ?: "",
                        versionId = o.string("version_id") ?: "",
                        decisionId = o.string("decision_id"),
                        triggerKind = o.string("trigger_kind") ?: "manual",
                        recordedAt = o.string("recorded_at") ?: "",
                        claimId = o.string("claim_id"),
                        parentOccurrenceId = o.string("parent_occurrence_id"),
                        completionId = o.string("completion_id"),
                        state = o.string("state") ?: "admitted",
                        error = o.string("error"),
                        steps = steps,
                        rawResult = null,
                    )
                }.orEmpty()
                RoutineHistoryPage(channelId, items, pageObj.string("next_cursor"))
            }.orEmpty()
            RoutineLibrary.build(workspaceId, rawTables, viewerActorId, devices, history)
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
