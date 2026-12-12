package studio.otherstuff.ambulando.app

import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.workspaces.*
import java.io.File
import java.net.URI
import java.util.Base64
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.transport.*

/** Run on an empty disposable fork installation, with the web SDK synthetic history in no-backup storage. */
class EncryptedWorkspaceJourneyTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun joinWriteReopenAndLock() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val history = File(context.noBackupFilesDir, "synthetic-history.json")
        assumeTrue(BuildConfig.TEST_FORK && history.exists())
        val fixture = Fixture(Json.parseToJsonElement(history.readText()).jsonObject)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun installFixture() = scenario.onActivity { activity ->
                val model = (activity.application as AmbulandoApplication).model(AppEnvironment.Production(context))
                activity.setContent { AmbulandoTheme { AmbulandoApp(model, fixture) } }
            }
            installFixture()
            clickTag("identity.mode")
            compose.onNodeWithTag("import.pin").performTextInput("583164")
            compose.onNodeWithTag("import.confirm").performTextInput("583164")
            clickTag("import.submit")
            waitFor(hasTestTag("connect.origin"))
            compose.onNodeWithTag("connect.origin").performSemanticsAction(SemanticsActions.SetText) {
                check(it(AnnotatedString(fixture.link)))
            }
            click("Join workspace")
            waitFor(hasTestTag("chat.composer"))
            compose.onNode(hasSetTextAction()).performTextInput("Synthetic conversation")
            clickTag("chat.send")
            click("Synthetic conversation")
            waitFor(hasText("Back to channel"))
            compose.onNode(hasSetTextAction()).performTextInput("Synthetic reply")
            clickTag("chat.send")
            waitFor(hasText("Synthetic reply"))
            click("Back to channel")
            clickTag("section.tasks")
            clickTag("tasks.new")
            compose.onNodeWithTag("edittask.title").performTextInput("Synthetic task")
            click("Save")
            click("Synthetic task")
            clickTag("task.edit")
            compose.onNodeWithTag("edittask.title").performTextReplacement("Synthetic updated task")
            click("Save")
            waitFor(hasTestTag("task.title") and hasText("Synthetic updated task"))
            clickTag("section.docs")
            click("New document")
            compose.onNodeWithText("Title").performTextInput("Synthetic document")
            waitFor(hasTestTag("doc.editor"))
            waitFor(hasTestTag("doc.save") and isEnabled())
            click("Save")
            click("Synthetic document")
            compose.onNodeWithText("Title").performTextReplacement("Synthetic updated document")
            waitFor(hasTestTag("doc.save") and isEnabled())
            clickTag("doc.save")
            waitFor(hasText("Synthetic updated document"))
            clickTag("sidebar.open")
            clickTag("sidebar.workspace")
            clickTag("workspace.switch.choose")
            clickTag("workspace.open.encrypted")
            waitFor(hasTestTag("chat.composer"))
            fixture.offline = true
            compose.onNodeWithTag("chat.composer").performTextInput("Synthetic offline post")
            clickTag("chat.send")
            waitFor(hasText("Retry (1)"))
            fixture.offline = false
            fixture.denyWrites = true
            click("Retry (1)")
            waitFor(hasText("The server denied access. Pending encrypted edits remain on this device."))
            fixture.denyWrites = false
            click("Retry (1)")
            waitFor(hasText("Synthetic offline post"))
            val model = (context.applicationContext as AmbulandoApplication).activeModel!!
            val ordinary = runBlocking {
                val account = requireNotNull(model.identityState?.npub)
                val connection = model.catalog.writer.saveConnection(ConnectionRecord.create(TowerOrigin("https://ordinary.invalid"), account, null))
                val workspace = WorkspaceRecord.parse(buildJsonObject {
                    put("identity", buildJsonObject { put("workspace_id", fixture.workspace); put("app_npub", account) })
                    put("label", "Ordinary fixture")
                })
                model.catalog.writer.replaceWorkspaces(connection.id, listOf(workspace))
                WorkspaceBoundary.of(connection, workspace).id
            }
            click("Lock")
            waitFor(hasText("Locked"))
            scenario.recreate()
            installFixture()
            compose.onNodeWithTag("lock.pin").performTextInput("583164")
            clickTag("lock.unlock")
            waitFor(hasText("Synthetic conversation"))
            compose.waitUntil(30000) { model.entries.any { it.id == ordinary } }
            compose.runOnIdle { model.setWorkspaceEnabled(model.entries.single { it.id == ordinary }, true) }
            compose.waitUntil(30000) { model.activeBoundaryId == ordinary }
            compose.waitUntil(30000) { model.enabledEntries.any { it.id == ordinary } }
            clickTag("sidebar.open")
            clickTag("sidebar.workspace")
            clickTag("workspace.switch.$ordinary")
            waitFor(hasTestTag("sidebar.open"))
            compose.waitUntil(10000) { model.activeBoundaryId == ordinary }
            compose.onNodeWithText("Synthetic conversation").assertDoesNotExist()
            clickTag("sidebar.open")
            clickTag("sidebar.workspace")
            clickTag("workspace.switch.encrypted")
            waitFor(hasText("Synthetic conversation"))
            check(fixture.accepts == 1)
        }
    }

    /** Black-box check run against the previous APK using its own vault reader and pilot screen. */
    @Test fun previousBuildReadsRetainedMembership() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyLegacy") == "true")
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("lock.pin") or hasText("Open encrypted test workspace"))
            if (compose.onAllNodesWithTag("lock.pin").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("lock.pin").performTextInput("583164")
                clickTag("lock.unlock")
            }
            click("Open encrypted test workspace")
            waitFor(hasText("Synthetic conversation"))
            click("Tasks")
            waitFor(hasText("Synthetic updated task"))
        }
    }

    /** Run in a fresh instrumentation process after the journey, with device networking disabled. */
    @Test fun reopenCachedWorkspaceOffline() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyOfflineRestart") == "true")
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(hasTestTag("lock.pin") or hasText("Synthetic conversation"))
            if (compose.onAllNodesWithTag("lock.pin").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("lock.pin").performTextInput("583164")
                clickTag("lock.unlock")
            }
            waitFor(hasText("Synthetic conversation"))
            clickTag("section.tasks")
            waitFor(hasText("Synthetic updated task"))
            clickTag("section.docs")
            waitFor(hasText("Synthetic updated document"))
        }
    }

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(45000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun click(text: String) {
        waitFor(hasText(text))
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun clickTag(tag: String) {
        waitFor(hasTestTag(tag))
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    private class Fixture(val history: JsonObject) : HttpTransport {
        private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private val anchor = history.getValue("anchor_event").jsonObject
        private val pins = Json.decodeFromString<List<String>>(anchor.getValue("content").jsonPrimitive.content)
        val workspace = pins[2]
        private val channel = "44444444-4444-4444-8444-444444444444"
        private val scope = "33333333-3333-4333-8333-333333333333"
        private val objectId = "55555555-5555-4555-8555-555555555555"
        private val code = b64(history.getValue("synthetic").jsonArray.map { it.jsonPrimitive.int.toByte() }.toByteArray())
        val link = "#e1-invite=" + b64(Json.encodeToString(listOf("wm-e1-invite", "2", "", workspace, pins[4],
            anchor.getValue("id").jsonPrimitive.content, pins[9], pins[10], code)).toByteArray())
        @Volatile var offline = false
        @Volatile var denyWrites = false
        var accepts = 0
        private val rows = mutableMapOf<String, MutableList<JsonObject>>()
        private var blob = byteArrayOf()

        override suspend fun send(request: HttpRequest): HttpResponse = synchronized(this) {
            val path = URI(request.url).path
            if (offline) throw java.io.IOException("Fixture offline")
            val family = if (request.method == "PATCH") path.substringBeforeLast('/').substringAfterLast('/') else path.substringAfterLast('/')
            val body = request.body?.decodeToString().orEmpty()
            check(!body.contains("Synthetic ") && !body.contains(code) && !request.url.contains(code))
            fun response(value: JsonElement) = HttpResponse(200, value.toString().toByteArray())
            val result = when {
                path.endsWith("/redeem") -> { accepts++; JsonObject(history.filterKeys { it in setOf("policy_event","anchor_event","grant_events","epochs") }) }
                path.endsWith("/encryption/state") -> buildJsonObject {
                    put("mode", "encrypted_active"); put("policies", JsonArray(listOf(history.getValue("policy_event"))))
                }
                family == "scopes" || family == "channels" -> buildJsonObject {
                    put(family, buildJsonArray { add(buildJsonObject {
                        put("workspace_id", workspace); put("id", if (family == "scopes") scope else channel)
                        put("scope_id", scope); put("name", "Fixture channel")
                    }) })
                }
                family == "acquire" -> buildJsonObject { put("lease", buildJsonObject {
                    put("id", "66666666-6666-4666-8666-666666666666"); put("lease_token", "fixture-lease")
                    put("entity_id", Json.parseToJsonElement(body).jsonObject.getValue("entity_id"))
                }) }
                family == "release" -> JsonObject(emptyMap())
                family == "prepare" -> buildJsonObject {
                    put("object_id", objectId); put("upload_url", "$E1_ORIGIN/api/v4/storage/$objectId")
                }
                request.method == "PUT" && family == objectId -> {
                    blob = Base64.getDecoder().decode(Json.parseToJsonElement(body).jsonObject.getValue("base64_data").jsonPrimitive.content)
                    JsonObject(emptyMap())
                }
                family == "complete" -> buildJsonObject { put("completed_at", "2026-01-01T00:00:00Z") }
                family == "content" -> return@synchronized HttpResponse(200, blob)
                request.method in setOf("POST", "PATCH") && family in setOf("messages","tasks","docs") -> {
                    if (denyWrites) return@synchronized HttpResponse(403, "{}".toByteArray())
                    val wire = Json.parseToJsonElement(body).jsonObject
                    val envelope = wire.getValue("e1").jsonObject
                    val manifest = Json.parseToJsonElement(envelope.getValue("m_event").jsonObject.getValue("content").jsonPrimitive.content).jsonArray
                    val header = manifest[2].jsonArray.map { it.jsonPrimitive.content }
                    check(header[3] == workspace && header[12] == channel)
                    val records = rows.getOrPut(family) { mutableListOf() }
                    val old = records.singleOrNull { it["id"] == JsonPrimitive(header[6]) }
                    if (request.method == "PATCH") {
                        check(path.endsWith(header[6]) && old != null && manifest[6].jsonPrimitive.content == "1")
                        val previous = old.getValue("metadata").jsonObject.getValue("e1").jsonObject.getValue("m_event").jsonObject
                        check(Json.parseToJsonElement(previous.getValue("content").jsonPrimitive.content).jsonArray[2].jsonArray[7] == manifest[5])
                        if (family == "docs") check(wire["lease_token"] == JsonPrimitive("fixture-lease"))
                    }
                    val row = buildJsonObject {
                        put("id", header[6]); put("workspace_id", workspace); put("channel_id", channel); put("row_version", if (old == null) 1 else 2)
                        put("metadata", buildJsonObject { put("e1", envelope) })
                        if (family == "messages") {
                            put("thread_id", header[13])
                            if (header[19] == "root") { check(wire["create_thread"] == JsonPrimitive(true)); put("thread_source_message_id", header[6]) }
                            else check(wire.getValue("thread_id").jsonPrimitive.content == header[13])
                        }
                    }
                    records.remove(old)
                    records.add(row)
                    row
                }
                request.method == "GET" && family in setOf("messages","tasks","docs") -> buildJsonObject {
                    val thread = URI(request.url).query.orEmpty().substringAfter("thread_id=", "").substringBefore('&')
                    put(family, JsonArray(rows[family].orEmpty().filter { thread.isEmpty() || it["thread_id"] == JsonPrimitive(thread) }))
                }
                else -> error("Unexpected fixture request")
            }
            response(result)
        }
    }
}
