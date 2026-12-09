package studio.otherstuff.ambulando.app.integration

import android.content.Intent
import android.os.SystemClock
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.briefing.Briefing
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.sample.SampleAuth
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.store.AccessTarget
import studio.otherstuff.ambulando.core.store.markAccessRemoved
import java.net.URI
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Run warm, blocked and offline in separate instrumentation processes on a disposable install. */
@RunWith(AndroidJUnit4::class)
class CachedBriefingDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun homeShowsPreviouslyReadBriefingAcrossProcessDeath() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val phase = InstrumentationRegistry.getArguments().getString("briefingPhase") ?: "warm"
        check(BuildConfig.DEBUG)
        val app = context.applicationContext as AmbulandoApplication
        check(app.activeModel == null)
        lateinit var model: AppModel
        val fixture = BriefingFixture(deny = phase == "denied")
        val offline = phase in setOf("offline", "revokedOffline")
        val grantAttempts = AtomicInteger()
        val grantGated = CompletableDeferred<Unit>()
        val returnGated = CompletableDeferred<Unit>()
        val holdReturn = java.util.concurrent.atomic.AtomicBoolean(false)
        val release = CompletableDeferred<Unit>()
        val attempted = ConcurrentLinkedQueue<String>()
        instrumentation.runOnMainSync {
            model = app.model(AppEnvironment.Sample(context))
            if (!offline) model.sampleTower!!.nativeRelationalFixture = fixture::respond
            model.sampleTower!!.offline = offline
            model.sampleTower!!.requestGate = { request ->
                val path = URI(request.url).path
                if (fixture.matches(path)) attempted.add(path)
                if (phase == "blocked") release.await()
                if (holdReturn.get() && path.endsWith("/channels/$CHANNEL")) {
                    returnGated.complete(Unit)
                    release.await()
                }
                if (path.endsWith("/channels/$CHANNEL/grants")) {
                    val count = grantAttempts.incrementAndGet()
                    if (phase == "denied" || phase in setOf("race", "switch") && count == 2) {
                        grantGated.complete(Unit)
                        release.await()
                    }
                }
            }
        }
        val start = SystemClock.elapsedRealtime()
        val intent = Intent(context, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true)
        try {
            ActivityScenario.launch<MainActivity>(intent).use {
                if (phase == "warm") {
                    compose.waitUntil(20_000) { model.workspaces.any { it.id == SampleIds.STUDIO } }
                    compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
                }
                compose.waitUntil(20_000) {
                    model.workspace?.id == SampleIds.STUDIO && model.section == AppSection.HOME
                }
                val activated = SystemClock.elapsedRealtime() - start
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("home.screen").fetchSemanticsNodes().isNotEmpty() }
                val homeReady = SystemClock.elapsedRealtime() - start
                val column = if (compose.onAllNodesWithTag("home.side").fetchSemanticsNodes().isEmpty()) "home.goals" else "home.side"
                compose.onNodeWithTag(column).performScrollToNode(hasTestTag("home.briefing"))
                if (phase == "revokedOffline") {
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithTag("home.briefing.unavailable").fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNodeWithText(PARAGRAPH).assertDoesNotExist()
                    return@use
                }
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText(PARAGRAPH).fetchSemanticsNodes().isNotEmpty()
                }
                val paint = SystemClock.elapsedRealtime() - start
                compose.onNodeWithText(PARAGRAPH).assertIsDisplayed()
                val responsesAtPaint = fixture.paths.size
                // Scope and File listings can also be requested by normal workspace hydration.
                fun count(suffix: String) = fixture.paths.count { it.endsWith(suffix) }
                if (phase == "warm") {
                    val baseline = InstrumentationRegistry.getArguments().getString("briefingBaseline") == "true"
                    if (!baseline) {
                        assertEquals(1, count("/versions/$VERSION/object"))
                        assertEquals(2, count("/channels/$CHANNEL/grants"))
                    }
                }
                if (phase == "blocked") {
                    assertFalse(release.isCompleted)
                    assertEquals(0, responsesAtPaint)
                    release.complete(Unit)
                    compose.waitUntil(10_000) { count("/channels/$CHANNEL/grants") >= 2 }
                    compose.waitUntil(10_000) {
                        val sync = model.active!!.engine.status.value
                        "daily-briefing" !in sync.running && "daily-briefing" !in sync.queued
                    }
                    assertEquals(2, count("/channels/$CHANNEL/grants"))
                    assertEquals(1, count("/channels/$CHANNEL"))
                    assertEquals(1, count("/versions/$VERSION/object"))
                }
                if (phase == "warmReturn") {
                    compose.waitUntil(10_000) { count("/channels/$CHANNEL/grants") >= 2 }
                    compose.waitUntil(10_000) {
                        val sync = model.active!!.engine.status.value
                        "daily-briefing" !in sync.running && "daily-briefing" !in sync.queued
                    }
                    compose.runOnIdle { model.section = AppSection.TASKS }
                    compose.onNodeWithText(PARAGRAPH).assertDoesNotExist()
                    holdReturn.set(true)
                    val returned = SystemClock.elapsedRealtime()
                    compose.runOnIdle { model.section = AppSection.HOME }
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithText(PARAGRAPH).fetchSemanticsNodes().isNotEmpty()
                    }
                    val returnPaint = SystemClock.elapsedRealtime() - returned
                    compose.waitUntil(10_000) { returnGated.isCompleted }
                    assertFalse(release.isCompleted)
                    val warmEvidence = "BRIEFING_HOME warmReturnToParagraphMs=$returnPaint exactChannelResponseHeld=true"
                    instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\n$warmEvidence\n") })
                    release.complete(Unit)
                }
                if (phase in setOf("race", "switch", "denied")) {
                    compose.waitUntil(10_000) { grantGated.isCompleted }
                    compose.onNodeWithText(PARAGRAPH).assertIsDisplayed()
                    when (phase) {
                        "race" -> runBlocking { model.store.writer.markAccessRemoved(SampleIds.STUDIO, AccessTarget.File(FILE)) }
                        "switch" -> compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.LAB }) }
                    }
                    if (phase == "switch") compose.waitUntil(10_000) { model.workspace?.id == SampleIds.LAB }
                    release.complete(Unit)
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithText(PARAGRAPH).fetchSemanticsNodes().isEmpty()
                    }
                    compose.onNodeWithText(PARAGRAPH).assertDoesNotExist()
                    if (phase == "switch") {
                        compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
                        compose.waitUntil(10_000) { model.workspace?.id == SampleIds.STUDIO }
                    }
                }
                val evidence = "BRIEFING_HOME phase=$phase launchToParagraphMs=$paint launchToActiveWorkspaceMs=$activated launchToHomeMs=$homeReady homeToParagraphMs=${paint - homeReady} responsesAtPaint=$responsesAtPaint" +
                    " matchingAttempts=${attempted.size} grantAttempts=${grantAttempts.get()}" +
                    " grantResponses=${count("/channels/$CHANNEL/grants")} exactChannel=${count("/channels/$CHANNEL")}" +
                    " versionObjects=${count("/versions/$VERSION/object")} channelFiles=${count("/channels/$CHANNEL/files")}"
                instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\n$evidence\n") })
            }
        } finally {
            release.complete(Unit)
        }
    }

    private class BriefingFixture(private val deny: Boolean) {
        val paths = ConcurrentLinkedQueue<String>()
        private val auth = SampleAuth()
        private val base = TowerAPI.base(SampleIds.STUDIO)
        private val scopeChannels = "$base/scopes/${SampleIds.SCOPE_AMBULANDO}/channels"
        private val channel = "$base/channels/$CHANNEL"
        private val file = "$base/files/$FILE"
        fun matches(path: String) = path == scopeChannels || path.startsWith(channel) || path.startsWith(file)

        fun respond(request: HttpRequest): HttpResponse? {
            val path = URI(request.url).path
            if (!matches(path) && path != "$base/members" && path != "$base/me") return null
            val owner = (auth.verify(request) as? SampleAuth.Result.Valid)?.npub ?: return null
            if (deny && path == "$channel/grants") {
                paths.add(path)
                return HttpResponse(403, "{}".toByteArray())
            }
            val author = SampleIds.ORBIT
            val metadata = jsonObjectOf("briefing" to jsonObjectOf(
                "schema_version" to 1, "owner_npub" to owner, "author_npub" to author))
            val channelRow = jsonObjectOf("id" to CHANNEL, "workspace_id" to SampleIds.STUDIO,
                "scope_id" to SampleIds.SCOPE_AMBULANDO, "kind" to "channel", "name" to "Briefings",
                "metadata" to JsonObject(metadata + ("system_key" to JsonPrimitive(Briefing.SYSTEM_KEY))))
            val now = Instant.now()
            val bytes = jsonObjectOf("schema" to "ambulando.briefing", "schema_version" to 1,
                "workspace_id" to SampleIds.STUDIO, "owner_npub" to owner, "author_npub" to author,
                "timezone" to "Australia/Perth", "entries" to jsonObjectOf(Briefing.today(now).toString() to
                    jsonObjectOf("generated_at" to Briefing.today(now).atStartOfDay(Briefing.ZONE).toInstant().toString(),
                        "paragraphs" to JsonArray(listOf(JsonPrimitive(PARAGRAPH))), "links" to JsonArray(emptyList()))))
                .toString().toByteArray()
            val fileRow = jsonObjectOf("id" to FILE, "workspace_id" to SampleIds.STUDIO,
                "scope_id" to SampleIds.SCOPE_AMBULANDO, "channel_id" to CHANNEL, "content_type" to Briefing.MIME,
                "display_name" to "Briefing", "metadata" to metadata, "current_version_id" to VERSION,
                "object" to jsonObjectOf("storage_object" to jsonObjectOf(
                    "is_public" to false, "size_bytes" to bytes.size, "sha256_hex" to Sha256Hex.of(bytes))))
            fun member(id: String, npub: String) = jsonObjectOf("actor" to jsonObjectOf("id" to id, "npub" to npub))
            fun grant(id: String) = jsonObjectOf("principal_type" to "actor", "principal_id" to id,
                "permissions" to JsonArray(listOf("channel.read", "file.read", "file.write", "channel.manage",
                    "channel.grants.manage").map(::JsonPrimitive)))
            val body = when (path) {
                "$base/me" -> jsonObjectOf("identity" to jsonObjectOf("workspace_id" to SampleIds.STUDIO,
                    "app_npub" to SampleIds.APP, "workspace_owner_npub" to owner))
                scopeChannels -> jsonObjectOf("channels" to JsonArray(listOf(channelRow)))
                channel -> jsonObjectOf("channel" to channelRow)
                "$channel/grants" -> jsonObjectOf("grants" to JsonArray(listOf(grant("owner"), grant("author"))))
                "$base/members" -> jsonObjectOf("members" to JsonArray(listOf(member("owner", owner), member("author", author))))
                "$channel/files" -> jsonObjectOf("files" to JsonArray(listOf(fileRow)))
                file -> jsonObjectOf("file" to fileRow)
                "$file/versions/$VERSION/object" -> {
                    paths.add(path)
                    return HttpResponse(200, bytes)
                }
                else -> return null
            }
            paths.add(path)
            return HttpResponse(200, body.toString().toByteArray())
        }
    }

    private companion object {
        const val CHANNEL = "66666666-6666-4666-8666-666666666666"
        const val FILE = "77777777-7777-4777-8777-777777777777"
        const val VERSION = "88888888-8888-4888-8888-888888888888"
        const val PARAGRAPH = "Previously verified briefing paragraph."
    }
}
