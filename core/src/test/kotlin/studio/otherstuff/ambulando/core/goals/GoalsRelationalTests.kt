package studio.otherstuff.ambulando.core.goals

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.sample.SampleSigners
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.store.*

class GoalsRelationalTests {
    private val id="11111111-1111-4111-8111-111111111111"
    private fun api(transport:HttpTransport)=TowerAPI(TowerClient(TowerOrigin("https://fixture.invalid"),transport,SampleSigners.primary))
    private fun response(value:JsonObject)=HttpResponse(200,value.toString().toByteArray(),mapOf("Content-Type" to "application/json"))
    private fun repository(api:TowerAPI,observed:Boolean=false)=GoalsRelational(api,TestKeys.NPUB,id,TestKeys.NPUB,TestKeys.NPUB,hadAuthority={observed})
    @Test fun nativeReadPostsUseReadReadinessAndOnlyExactKnownRoutes():Unit=runBlocking {
        val paths=mutableListOf<String>()
        val reads=object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse{paths+=request.url;return response(jsonObjectOf("version" to 1,"authority" to null))}}
        val writes=object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse=error("write gated")}
        val a=api(GoalsTransport(reads,writes));val repo=repository(a)
        assertEquals("legacy",repo.mode(id));assertTrue(paths.single().endsWith("/status"));a.client.request(method="POST",path="/api/v4/workspaces/${TestKeys.NPUB}/apps/${TestKeys.NPUB}/db/native-v1/$id/read",jsonBody="{}".toByteArray());assertTrue(paths.last().endsWith("/read"))
        assertThrows(IllegalStateException::class.java){runBlocking{a.client.request(method="POST",path="/api/v4/arbitrary/status")}}
        assertThrows(IllegalStateException::class.java){runBlocking{a.client.request(method="POST",path="/api/v4/workspaces/a/apps/b/db/native-v1/$id/batch")}}
    }
    @Test fun missingAuthorityAfterObservedRelationalNeverDowngrades():Unit=runBlocking {
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest)=response(jsonObjectOf("version" to 1,"authority" to null))})
        assertThrows(GoalSaveFailed::class.java){runBlocking{GoalsRelational(a,TestKeys.NPUB,id,TestKeys.NPUB,TestKeys.NPUB,hadAuthority={true},hadChannelAuthority={it==id}).mode(id)}}
    }
    @Test fun unavailableNamespaceAfterObservedAuthorityRetainsContentError():Unit=runBlocking {
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest)=HttpResponse(404,"{\"code\":\"namespace_not_available\"}".toByteArray())})
        assertThrows(GoalSaveFailed::class.java){runBlocking{repository(a,true).mode(id)}}
        assertEquals("legacy",repository(a,false).mode(id))
    }
    @Test fun observedPersonalAuthorityDoesNotMakeOrdinaryChannelAnOutage():Unit=runBlocking {
        val channels=mutableListOf<String>()
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse {
            val channel=Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject.string("channel_id")!!
            channels+=channel
            return response(jsonObjectOf("version" to 1,"authority" to if(channel==id) jsonObjectOf("mode" to "active") else null))
        }})
        val repo=repository(a,true)
        assertEquals("relational",repo.mode(id))
        assertEquals("legacy",repo.mode("22222222-2222-4222-8222-222222222222"))
        assertEquals(2,channels.size)
    }

    @Test fun channelAuthorityPersistsAcrossRepositoryRecreationAndNeverDowngradesItsChannel():Unit=runBlocking {
        var active=true;val remembered=mutableSetOf<String>()
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest)=response(jsonObjectOf("version" to 1,"authority" to if(active)jsonObjectOf("mode" to "active")else null))})
        fun repo()=GoalsRelational(a,TestKeys.NPUB,id,TestKeys.NPUB,TestKeys.NPUB,
            rememberChannelAuthority={remembered+=it},hadChannelAuthority={it in remembered})
        assertEquals("relational",repo().mode(id));active=false
        assertThrows(GoalSaveFailed::class.java){runBlocking{repo().mode(id)}}
        assertEquals("legacy",repo().mode("22222222-2222-4222-8222-222222222222"))
    }

    @Test fun namespaceDisappearanceAfterInMemoryObservationNeverDowngradesOtherChannels():Unit=runBlocking {
        var missing=false
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest)=if(missing)HttpResponse(404,"{}".toByteArray())else response(jsonObjectOf("version" to 1,"authority" to jsonObjectOf("mode" to "active")))})
        val repo=repository(a);assertEquals("relational",repo.mode(id));missing=true
        assertThrows(GoalSaveFailed::class.java){runBlocking{repo.mode("22222222-2222-4222-8222-222222222222")}}
    }
    @Test fun absentAuthorityIsNotLegacyWhenFencedOrMalformed():Unit=runBlocking {
        var reply=jsonObjectOf("version" to 1,"authority" to null,"fence" to jsonObjectOf("active" to true))
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest)=response(reply)})
        assertEquals("frozen",repository(a).mode(id))
        reply=jsonObjectOf("version" to 1)
        assertThrows(TowerError.Malformed::class.java){runBlocking{repository(a).mode(id)}}
        reply=jsonObjectOf("version" to 1,"authority" to "unexpected")
        assertThrows(TowerError.Malformed::class.java){runBlocking{repository(a).mode(id)}}
    }

    @Test fun snapshotRestartsAcrossTablesAndChecksFinalGeneration():Unit=runBlocking {
        var changed=false;var checks=0
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse{
            val body=Json.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
            if(body.string("table")=="goal_checkpoints" && !changed){changed=true;return HttpResponse(409,"{\"code\":\"snapshot_changed\"}".toByteArray())}
            if(flexibleInt(body["limit"])==1)checks++
            return response(jsonObjectOf("version" to 1,"generation" to if(changed)"2" else "1","rows" to JsonArray(emptyList()),"has_more" to false,"next_after" to null))
        }})
        val result=repository(a).snapshot(id);assertEquals("2",result.generation);assertEquals(1,checks);assertEquals(4,result.tables.size)
    }
    @Test fun normalizedRowsKeepStableFileMentionIdentityAndExtensions() {
        val repo=repository(api(object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse=error("no network")}))
        val scope=jsonObjectOf("workspace_id" to id,"channel_id" to id,"owner_npub" to TestKeys.NPUB,"goal_id" to id)
        val parent=JsonObject(scope+jsonObjectOf("id" to id,"revision" to 4,"name" to "SQL goal","description" to "Retained identity","status" to "active","created_at" to "2026-11-27T00:00:00Z","updated_at" to "2026-11-27T00:00:00Z","default_channel_id" to id,"extensions" to jsonObjectOf("future" to true).toString()))
        val cp=JsonObject(scope+jsonObjectOf("id" to "$id:cp:cp-text","checkpoint_id" to "cp-text","title" to "Step","position" to 0,"reached" to true,"extensions" to jsonObjectOf("future_cp" to "kept").toString()))
        val pin=JsonObject(scope+jsonObjectOf("id" to "$id:pin:file:$id","lane" to "pin","kind" to "file","record_id" to id,"position" to 0,"extensions" to jsonObjectOf("future_pin" to 9).toString()))
        val result=repo.documents(GoalsRelational.Snapshot("1",mapOf("goals_authority" to listOf(jsonObjectOf("contract_version" to 1,"schema_version" to "ambulando-goals-relational-1")),"goals" to listOf(parent),"goal_checkpoints" to listOf(cp),"goal_associations" to listOf(pin)))).single()
        assertEquals(id,result.id);assertEquals("sql:4",result.versionId);assertEquals("cp-text",result.goal.checkpoints.single().id)
        assertEquals(JsonPrimitive(true),result.goal.extra["future"]);assertEquals(JsonPrimitive("kept"),result.goal.checkpoints.single().extra["future_cp"])
        assertEquals(id,result.goal.defaultChannelId);assertEquals(GoalLinkType.FILE,result.goal.pinnedRefs.single().type);assertTrue(result.goal.links.isEmpty())
        assertTrue(GoalFiles.isGoal(result.file))
    }
    @Test fun committedCreateWithDroppedResponseReplaysExactDurableRequestAfterRelaunch():Unit=runBlocking {
        val directory=java.nio.file.Files.createTempDirectory("goals-pending-recovery").toFile()
        try {
            val receipts=hashMapOf<String,String>();var drop=true;var inserts=0
            val transport=object:HttpTransport {override suspend fun send(request:HttpRequest):HttpResponse {
                val text=request.body!!.toString(Charsets.UTF_8);val body=Json.parseToJsonElement(text).jsonObject
                val operation=body.string("operation_id")!!
                if(receipts.putIfAbsent(operation,text)==null)inserts++ else assertEquals(receipts[operation],text)
                if(drop){drop=false;throw java.io.IOException("response lost after commit")}
                return response(jsonObjectOf("version" to 1,"operation_id" to operation))
            }}
            fun repo(store:studio.otherstuff.ambulando.core.store.LocalStore)=GoalsRelational(api(transport),TestKeys.NPUB,id,TestKeys.NPUB,TestKeys.NPUB,
                loadPending={store.reader.state("pending")?.let{Json.parseToJsonElement(it).jsonObject}},savePending={store.writer.setState("pending",it?.toString())})
            studio.otherstuff.ambulando.core.store.LocalStore(directory).use { store ->
                assertThrows(java.io.IOException::class.java){runBlocking{repo(store).submit(id,listOf(jsonObjectOf("kind" to "insert","table" to "goals","id" to id,"data" to jsonObjectOf("name" to "Original draft"))))}}
                assertNotNull(store.reader.state("pending"))
            }
            studio.otherstuff.ambulando.core.store.LocalStore(directory).use { store ->
                assertThrows(GoalSaveFailed::class.java){runBlocking{repo(store).submit(id,listOf(jsonObjectOf("kind" to "insert","table" to "goals","id" to "different","data" to jsonObjectOf("name" to "Must not duplicate"))))}}
                assertNull(store.reader.state("pending"));assertEquals(1,inserts)
            }
        }finally{directory.deleteRecursively()}
    }

    @Test fun replayedDeleteRecordsMarkerBeforeClearingPendingAndRejectsDelayedSnapshots(): Unit = runBlocking {
        var pending: JsonObject? = null
        var deleted = false
        var drop = true
        val fixture = Json.parseToJsonElement(javaClass.getResource("/goals/relational-current-v1.json")!!.readText())
        val tables = fixture.jsonObject.getValue("tables").jsonObject
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val body = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                if (request.url.endsWith("/query")) {
                    // An earlier query finishes after the replay with a pre-delete generation.
                    return response(jsonObjectOf("version" to 1, "generation" to "1", "has_more" to false,
                        "rows" to tables.getValue(body.string("table")!!)))
                }
                assertTrue(request.url.endsWith("/batch"))
                assertEquals(pending, body)
                if (drop) { drop = false; throw java.io.IOException("Response lost") }
                return response(jsonObjectOf("version" to 1))
            }
        }
        fun repo() = GoalsRelational(api(transport), TestKeys.NPUB, id, TestKeys.NPUB, "npub1fixture",
            loadPending = { pending }, savePending = { if (it == null) assertTrue(deleted); pending = it },
            rememberDeleted = { assertEquals(id, it); deleted = true }, wasDeleted = { deleted && it == id })
        val op = jsonObjectOf("table" to "goals", "kind" to "update", "id" to id,
            "expected_revision" to 7, "data" to jsonObjectOf("tombstoned_at" to "2026-12-19T00:00:00Z"))
        assertTrue(runCatching { repo().submit(id, listOf(op)) }.exceptionOrNull() is java.io.IOException)
        assertFalse(deleted)
        assertTrue(runCatching { repo().submit(id, emptyList()) }.exceptionOrNull() is GoalSaveFailed)
        assertTrue(deleted)
        assertNull(pending)
        assertTrue(repo().list(id).isEmpty())
        assertTrue(runCatching { repo().read(id) }.exceptionOrNull() is GoalError.Retired)
    }

    @Test fun stagingBeforeFenceKeepsLegacyButFencedOrObservedNeverDowngrades():Unit=runBlocking {
        var fenced=false
        val a=api(object:HttpTransport {override suspend fun send(request:HttpRequest)=response(jsonObjectOf("version" to 1,"authority" to jsonObjectOf("mode" to "staging","revision" to "1"),"fence" to jsonObjectOf("active" to fenced,"revision" to "2")))})
        assertEquals("legacy",repository(a).mode(id));fenced=true;assertEquals("frozen",repository(a).mode(id));fenced=false
        assertEquals("frozen",GoalsRelational(a,TestKeys.NPUB,id,TestKeys.NPUB,TestKeys.NPUB,hadChannelAuthority={it==id}).mode(id))
    }
    @Test fun linkMovesAndTombstonesUseGuardedHistoryBatches(): Unit = runBlocking {
        val fixture = Json.parseToJsonElement(javaClass.getResource("/goals/relational-current-v1.json")!!.readText())
        val tables = fixture.jsonObject.getValue("tables").jsonObject.mapValues { (_, v) -> v.jsonArray.map { it.jsonObject } }.toMutableMap()
        val base = tables.getValue("goals").single()
        val b = "22222222-2222-4222-8222-222222222222"
        val c = "33333333-3333-4333-8333-333333333333"
        fun row(key: String, tree: GoalTree) = JsonObject(base + jsonObjectOf("id" to key,
            "extensions" to tree.write(plannedGoal("Test")).extra.toString()))
        tables["goals"] = listOf(base, row(b, GoalTree(before = setOf(id))), row(c, GoalTree()))
        val batches = mutableListOf<List<JsonObject>>()
        var refuse = false
        var disconnected = false
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val body = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                return when (request.url.substringAfterLast('/')) {
                    "status" -> response(jsonObjectOf("version" to 1, "authority" to jsonObjectOf("mode" to "active")))
                    "query" -> if (disconnected) throw java.io.IOException("Offline after delete") else response(jsonObjectOf("version" to 1, "generation" to batches.size.toString(),
                        "has_more" to false, "rows" to JsonArray(tables.getValue(body.string("table")!!))))
                    "batch" -> {
                        val ops = body.getValue("operations").jsonArray.map { it.jsonObject }
                        batches.add(ops)
                        if (ops.any { it.obj("data")?.string("tombstoned_at") != null }) disconnected = true
                        assertTrue(ops.none { it.string("kind") == "delete" })
                        val updates = ops.filter { it.string("table") == "goals" }
                        assertEquals(updates.size, ops.count { it.string("table") == "goal_history" })
                        if (refuse) return HttpResponse(409, """{"code":"row_conflict"}""".toByteArray())
                        tables["goals"] = tables.getValue("goals").map { row ->
                            val update = updates.singleOrNull { it.string("id") == row.string("id") }
                            if (update == null) row else {
                                assertEquals(flexibleLong(row["revision"]), flexibleLong(update["expected_revision"]))
                                JsonObject(row + update.getValue("data").jsonObject +
                                    ("revision" to JsonPrimitive(update.getValue("expected_revision").jsonPrimitive.int + 1)))
                            }
                        }
                        response(jsonObjectOf("version" to 1))
                    }
                    else -> error("Unexpected route")
                }
            }
        }
        val repo = GoalsRelational(api(transport), TestKeys.NPUB, id, TestKeys.NPUB, "npub1fixture")
        suspend fun delete(doc: GoalDocument) = repo.changeTree(id, doc, doc.goal.tree!!, null, false, mutation = PlanMutation.Delete)
        val docs = repo.list(id).associateBy { it.id }
        val a = docs.getValue(id)
        val old = GoalRelation(a, docs.getValue(b), false)
        val next = old.copy(target = docs.getValue(c))
        assertTrue(runCatching { delete(a) }.exceptionOrNull() is GoalError.Invalid)
        assertTrue(runCatching { delete(a.copy(versionId = "sql:1")) }.exceptionOrNull() is GoalError.Conflict)
        assertTrue(runCatching { old.replace(docs, old.copy(target = a)) }.isFailure)
        assertTrue(runCatching { old.replace(docs, next.copy(target = next.target.copy(versionId = "stale"))) }.isFailure)
        assertTrue(runCatching { old.replace(docs, old) }.isFailure)
        val loop = a.copy(goal = GoalTree(before = setOf(c)).write(a.goal))
        assertTrue(runCatching { old.replace(docs + (id to loop), next) }.isFailure)
        assertTrue(batches.isEmpty())
        suspend fun move() = repo.changeTree(id, old.target, old.target.goal.tree!!, null, false,
            mutation = PlanMutation.Replace(old, next))
        refuse = true
        assertTrue(runCatching { move() }.isFailure)
        assertEquals(setOf(id), repo.list(id).single { it.id == b }.goal.tree!!.before)
        refuse = false
        val moved = move().associateBy { it.id }
        assertEquals(2, batches.size)
        assertEquals(3, batches.last().count { it.string("table") == "goals" })
        assertEquals(emptySet<String>(), moved.getValue(b).goal.tree!!.before)
        assertEquals(setOf(id), moved.getValue(c).goal.tree!!.before)
        val relation = GoalRelation(moved.getValue(id), moved.getValue(c), false)
        val removed = repo.changeTree(id, relation.target, relation.target.goal.tree!!, null, false,
            mutation = PlanMutation.Replace(relation, null))
        val deleted = removed.single { it.id == id }
        assertEquals(setOf(b, c), delete(deleted).map { it.id }.toSet())
        assertTrue(disconnected)
        disconnected = false
        val stamps = batches.last().filter { it.string("table") in setOf("goals", "goal_history") }
            .map { it.getValue("data").jsonObject.string("tombstoned_at") }
        assertEquals(2, stamps.size)
        assertNotNull(stamps.distinct().single())
        assertTrue(runCatching { delete(deleted) }.isFailure)
        assertEquals(4, batches.size)
    }

    @Test fun promotionGuardsSourceAndCommitsBothHistoriesInOneBatch(): Unit = runBlocking {
        val fixture = Json.parseToJsonElement(javaClass.getResource("/goals/relational-current-v1.json")!!.readText())
        val tables = fixture.jsonObject.getValue("tables").jsonObject.mapValues { (_, v) -> v.jsonArray.map { it.jsonObject } }.toMutableMap()
        var batches = 0
        val target = checkpointTarget(id, id, id, "cp-string")
        val second = "55555555-5555-4555-8555-555555555555"
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val body = Json.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
                assertEquals(id, body.string("channel_id"))
                return when (request.url.substringAfterLast('/')) {
                    "status" -> response(jsonObjectOf("version" to 1, "authority" to jsonObjectOf("mode" to "active")))
                    "query" -> response(buildJsonObject {
                        put("version", 1)
                        put("generation", batches.toString())
                        put("has_more", false)
                        put("rows", JsonArray(tables.getValue(body.string("table")!!)))
                    })
                    "batch" -> {
                        batches++
                        val ops = body.getValue("operations").jsonArray.map { it.jsonObject }
                        assertTrue(ops.none { it.string("kind") == "delete" })
                        assertEquals(2, ops.count { it.string("table") == "goal_history" })
                        if (batches == 2) {
                            val updates = ops.filter { it.string("table") == "goals" }
                            assertTrue(updates.all { it.string("kind") == "update" })
                            assertEquals(mapOf(second to 7, target to 2), updates.associate {
                                it.string("id")!! to it.getValue("expected_revision").jsonPrimitive.int
                            })
                            tables["goals"] = tables.getValue("goals").map { row ->
                                val update = updates.singleOrNull { it.string("id") == row.string("id") }
                                if (update == null) row else JsonObject(row + update.getValue("data").jsonObject +
                                    ("revision" to JsonPrimitive(update.getValue("expected_revision").jsonPrimitive.int + 1)))
                            }
                            return response(jsonObjectOf("version" to 1))
                        }
                        assertEquals(2, ops.count { it.string("table") == "goal_checkpoint_history" })
                        assertEquals(2, ops.count { it.string("table") == "goal_association_history" })
                        val rows = ops.filter { it.string("table") == "goals" }
                        val update = rows.single { it.string("kind") == "update" }
                        assertEquals(id, update.string("id"))
                        assertEquals(7, update.getValue("expected_revision").jsonPrimitive.int)
                        val insert = rows.single { it.string("kind") == "insert" }
                        assertEquals(target, insert.string("id"))
                        val old = tables.getValue("goals").single()
                        tables["goals"] = listOf(
                            JsonObject(old + update.getValue("data").jsonObject + ("revision" to JsonPrimitive(8))),
                            JsonObject(insert.getValue("data").jsonObject + jsonObjectOf("id" to target,
                                "channel_id" to id, "workspace_id" to id, "revision" to 1))
                        )
                        response(jsonObjectOf("version" to 1))
                    }
                    else -> error("Unexpected route")
                }
            }
        }
        val repo = GoalsRelational(api(transport), TestKeys.NPUB, id, TestKeys.NPUB, "npub1fixture")
        val doc = repo.list(id).single()
        suspend fun promote() = repo.changeTree(id, doc, doc.goal.tree!!, null, false, checkpoint = "cp-string")
        val saved = promote().associateBy { it.id }
        val source = saved.getValue(id).goal
        assertEquals(doc.goal.checkpoints, source.checkpoints)
        assertEquals(doc.goal.links, source.links)
        assertEquals(doc.goal.pinnedRefs, source.pinnedRefs)
        assertEquals(doc.goal.extra["future"], source.extra["future"])
        assertEquals(target, source.checkpointTargets["cp-string"])
        assertEquals(setOf(id), saved.getValue(target).goal.tree!!.parents)
        assertThrows(GoalError.Conflict::class.java) { runBlocking { promote() } }
        assertEquals(1, batches)

        // Another plan has a checkpoint with the same local ID. The shared target was edited meanwhile.
        val rows = tables.getValue("goals")
        tables["goals"] = listOf(rows.first(),
            JsonObject(rows.last() + jsonObjectOf("revision" to 2, "name" to "Edited elsewhere")),
            JsonObject(rows.first() + jsonObjectOf("revision" to 7, "id" to second, "extensions" to "{}")))
        val cp = tables.getValue("goal_checkpoints").first()
        tables["goal_checkpoints"] = tables.getValue("goal_checkpoints") +
            JsonObject(cp + jsonObjectOf("id" to "$second:cp:cp-string", "goal_id" to second))
        val all = repo.list(id).associateBy { it.id }
        val next = all.getValue(second)
        suspend fun reuse(selected: GoalDocument) =
            repo.changeTree(id, next, next.goal.tree!!, null, false, checkpoint = "cp-string", existing = selected)
        assertThrows(GoalError.Conflict::class.java) { runBlocking { reuse(saved.getValue(target)) } }
        assertEquals(1, batches)
        val result = reuse(all.getValue(target)).associateBy { it.id }
        assertEquals(setOf(id, second, target), result.keys)
        assertEquals("Edited elsewhere", result.getValue(target).goal.name)
        assertEquals(GoalStatus.COMPLETED, result.getValue(target).goal.status)
        assertEquals(GoalPhase.DONE, result.getValue(target).goal.tree!!.phase)
        assertEquals(all.getValue(target).goal.targetDate, result.getValue(target).goal.targetDate)
        assertEquals(setOf(id, second), result.getValue(target).goal.tree!!.parents)
        for (key in listOf(id, second)) {
            val parent = result.getValue(key).goal
            assertEquals(target, parent.checkpointTargets["cp-string"])
            assertTrue(target in parent.tree!!.before)
            assertFalse(parent.activeCheckpoints.any { it.id == "cp-string" })
        }
        assertEquals(2, batches)
    }

    @Test fun sharedIndependentMapperGoldenPreservesNumericLexemesDatesAndOrderedChildren() {
        val root=Json.parseToJsonElement(javaClass.getResource("/goals/relational-current-v1.json")!!.readText()).jsonObject
        val tables=root.getValue("tables").jsonObject.mapValues{(_,v)->v.jsonArray.map{it.jsonObject}}
        val repo=GoalsRelational(api(object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse=error("no network")}),TestKeys.NPUB,id,TestKeys.NPUB,"npub1fixture")
        val doc=repo.documents(GoalsRelational.Snapshot("12",tables)).single()
        assertEquals("2026-12-01",doc.goal.startDate);assertEquals(listOf("cp-string","cp-last"),doc.goal.checkpoints.map{it.id})
        assertEquals("9007199254740993",doc.goal.extra.getValue("future").jsonObject.getValue("integer").jsonPrimitive.content)
        assertEquals("0.123456789012345678901",doc.goal.extra.getValue("future").jsonObject.getValue("decimal").jsonPrimitive.content)
        assertEquals(GoalLinkType.CHAT,doc.goal.links.single().type);assertEquals(GoalLinkType.DOC,doc.goal.pinnedRefs.single().type)
        val newer=tables.toMutableMap();newer["goals_authority"]=listOf(jsonObjectOf("contract_version" to 1,"schema_version" to "future-2"))
        assertThrows(GoalError.Unsupported::class.java){repo.documents(GoalsRelational.Snapshot("13",newer))}
    }
    @Test fun relationalCacheSurvivesAuthorityOutageWithoutOverwritingRetainedFileHistory():Unit=runBlocking {
        val h=studio.otherstuff.ambulando.core.sample.SampleHarness();val w=studio.otherstuff.ambulando.core.sample.SampleIds.STUDIO
        val directory=java.nio.file.Files.createTempDirectory("goals-sql-cache").toFile()
        try{LocalStore(directory).use{store->
            val local=GoalsLocalContent(store,w,TestKeys.NPUB)
            val seed=GoalsController(h.api,w,h.app,TestKeys.NPUB,local){true};seed.refresh();seed.setUp(null,emptyList())
            val legacy=seed.create(Goal.create("Old source","Retained original"));val source=store.reader.file(w,legacy.id)!!
            val sql=legacy.copy(file=FileRecord.parse(JsonObject(legacy.file.raw+("goals_authority" to JsonPrimitive("relational")))),versionId="sql:7",goal=Goal.create("Current SQL content","Retained current cache"))
            local.save(seed.state.value.copy(goals=listOf(sql)))
            assertEquals(source.storageObjectId,store.reader.file(w,legacy.id)!!.storageObjectId)
            val transport=object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse=if(request.url.contains("/db/native-v1/"))HttpResponse(404,"{\"code\":\"namespace_not_available\"}".toByteArray())else h.tower.send(request)}
            val a=TowerAPI(TowerClient(h.client.origin,transport,SampleSigners.primary));a.goalsRelational=GoalsRelational(a,TestKeys.NPUB,w,h.app,TestKeys.NPUB,hadAuthority={true})
            val opened=GoalsController(a,w,h.app,TestKeys.NPUB,local){true};opened.refresh()
            assertEquals("Current SQL content",opened.state.value.goals.single().goal.name);assertNotNull(opened.state.value.error)
            assertEquals("sql:7",local.load()!!.goals.single().versionId)
        }}finally{directory.deleteRecursively()}
    }

    @Test fun explicitAuthorizedSqlReferenceUsesActualRowAclWithoutRequiringPersonalHome():Unit=runBlocking {
        val root=Json.parseToJsonElement(javaClass.getResource("/goals/relational-current-v1.json")!!.readText()).jsonObject
        val tables=root.getValue("tables").jsonObject
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse {
            check(request.url.contains("/db/native-v1/")){"Explicit row access must not enumerate a personal home"}
            val body=Json.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
            return if(request.url.endsWith("/read"))response(jsonObjectOf("version" to 1,"channel_id" to id,"row" to tables.getValue("goals").jsonArray.single()))
            else response(jsonObjectOf("version" to 1,"generation" to "12","rows" to tables.getValue(body.string("table")!!),"has_more" to false,"next_after" to null))
        }})
        assertEquals("Shared normalized goal",repository(a).read(id).goal.name)
    }
    @Test fun deniedPrimarySqlReferencePreserves403WithoutPersonalDiscoveryOrFileFallback():Unit=runBlocking {
        var calls=0
        val a=api(object:HttpTransport{override suspend fun send(request:HttpRequest):HttpResponse{calls++;return HttpResponse(403,"{\"code\":\"permission_denied\"}".toByteArray())}})
        val failure=assertThrows(TowerError.Http::class.java){runBlocking{repository(a).read(id)}}
        assertEquals(403,failure.status);assertEquals(1,calls)
    }

    @Test fun predecessorAndBothHistoriesAreOneConditionalBatchEvenWhenDenied(): Unit = runBlocking {
        val batches = mutableListOf<JsonObject>()
        val scope = jsonObjectOf("workspace_id" to id, "channel_id" to id, "owner_npub" to TestKeys.NPUB,
            "id" to id, "revision" to 4)
        val marker = JsonObject(scope + jsonObjectOf("mode" to "relational", "contract_version" to 1, "schema_version" to "ambulando-goals-relational-1"))
        var parent = JsonObject(scope + jsonObjectOf("name" to "Launch Videos", "description" to "Launch",
            "status" to "active", "created_at" to "2026-11-27T00:00:00Z", "updated_at" to "2026-11-27T00:00:00Z",
            "extensions" to "{}"))
        val repo = repository(api(object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val body = Json.parseToJsonElement(request.body!!.toString(Charsets.UTF_8)).jsonObject
                if (request.url.endsWith("/status")) return response(jsonObjectOf("version" to 1,
                    "authority" to jsonObjectOf("mode" to "active")))
                if (request.url.endsWith("/batch")) {
                    batches.add(body)
                    return HttpResponse(403, """{"code":"permission_denied"}""".toByteArray())
                }
                val rows = when (body.string("table")) {
                    "goals" -> listOf(parent)
                    "goals_authority" -> listOf(marker)
                    else -> emptyList()
                }
                return response(jsonObjectOf("version" to 1, "generation" to "1", "rows" to JsonArray(rows), "has_more" to false))
            }
        }))
        val active = parent
        parent = JsonObject(parent + jsonObjectOf("status" to "completed"))
        val done = repo.list(id).single()
        val denied = runCatching { repo.changeTree(id, done, done.goal.tree!!, plannedGoal("Extra step"), true) }
        assertEquals("Reopen this goal before adding a step.", denied.exceptionOrNull()?.message)
        assertEquals(0, batches.size)
        parent = active
        val doc = repo.list(id).single()
        val failed = runCatching { repo.changeTree(id, doc, GoalTree(), plannedGoal("People and Agent Rigs"), true) }
        assertEquals(403, (failed.exceptionOrNull() as TowerError.Http).status)
        val ops = batches.single().objects("operations")!!
        assertEquals(2, ops.count { it.string("table") == "goal_history" })
        val goals = ops.filter { it.string("table") == "goals" }
        val created = goals.single { it.string("kind") == "insert" }
        val updated = goals.single { it.string("kind") == "update" }
        assertEquals(4, flexibleInt(updated["expected_revision"]))
        val extra = Json.parseToJsonElement(updated.obj("data")!!.string("extensions")!!).jsonObject
        assertEquals(created["id"], extra.getValue(TREE_KEY).jsonObject.getValue("predecessor_ids").jsonArray.single())
    }
    @Test fun rejectedReplayClearsOnlyDefinitiveFailuresAndAllowsNextSave(): Unit = runBlocking {
        for (status in listOf(403, 409)) {
            var attempts = 0
            var pending: JsonObject? = null
            val transport = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse = when (++attempts) {
                    1 -> throw java.io.IOException("lost")
                    2 -> HttpResponse(status, """{"code":"row_conflict"}""".toByteArray())
                    else -> response(jsonObjectOf("version" to 1))
                }
            }
            val repo = GoalsRelational(api(transport), TestKeys.NPUB, id, TestKeys.NPUB, TestKeys.NPUB,
                loadPending = { pending }, savePending = { pending = it })
            assertTrue(runCatching { repo.submit(id, emptyList()) }.isFailure)
            assertNotNull(pending)
            assertTrue(runCatching { repo.submit(id, emptyList()) }.isFailure)
            assertNull(pending)
            repo.submit(id, emptyList())
            assertEquals(3, attempts)
        }
    }
}
