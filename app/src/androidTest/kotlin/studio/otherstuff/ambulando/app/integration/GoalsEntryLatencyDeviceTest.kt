package studio.otherstuff.ambulando.app.integration

import android.content.ContextWrapper
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.*
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.goals.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Actual GoalsScreen -> AppModel controller -> durable local store with all remote requests held. */
@RunWith(AndroidJUnit4::class)
class GoalsEntryLatencyDeviceTest {
    @get:Rule val compose=createComposeRule()
    private class Memory:VaultSecretStore {
        private var bytes:ByteArray?=null
        override fun read()=bytes?.copyOf()
        override fun write(bytes:ByteArray){this.bytes=bytes.copyOf()}
    }
    @Test fun actualWorkspaceGoalsEntryAndSixReturnsRemainUsableDuringStalledRefresh() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val base=instrumentation.targetContext
        val root=File(base.cacheDir,"goals-entry-${java.util.UUID.randomUUID()}").also{it.mkdirs()}
        val context=object:ContextWrapper(base){override fun getCacheDir()=File(root,"cache").also{it.mkdirs()}}
        val identity=IdentityService(File(root,"vault"),Memory())
        val npub=runBlocking{identity.importIdentity(Bech32.encode("nsec",ByteArray(32){31}),"123456").npub!!}
        val tower=SampleTower(File(root,"tower")).also{it.prepare(npub)}
        tower.nativeRelationalFixture = ::standardGoalFixtureState
        lateinit var model:AppModel
        compose.runOnUiThread {model=AppModel(AppEnvironment.Sample(context),context,AppSessionDependencies(identity,tower,tower.events),restoreInteractiveIdentity=false)}
        val release=CompletableDeferred<Unit>();val requests=AtomicInteger()
        try {
            compose.waitUntil(30000){model.active?.validated==true}
            compose.runOnIdle{model.selectWorkspace(model.workspaces.first{it.id==SampleIds.STUDIO})}
            compose.waitUntil(15000){model.workspace?.id==SampleIds.STUDIO && model.active?.validated==true}
            runBlocking{model.sharedEngine.waitUntilIdle()}
            val own=runBlocking {
                val personal=model.goalsController()!!
                personal.refresh();if(personal.state.value.space is GoalsSpaceState.NeedsSetup)personal.setUp(null,emptyList())
                val doc=personal.create(Goal.create("Available local goal","Must render during stalled discovery"))
                personal.edit(doc.id,GoalEdit.AddCheckpoint(GoalCheckpoint("one","Done")),GoalEdit.SetReached("one",false,true))
                doc
            }
            tower.requestGate={requests.incrementAndGet();release.await()}
            val show=mutableStateOf(true)
            val start=SystemClock.elapsedRealtime()
            compose.setContent {
                CompositionLocalProvider(LocalAppServices provides AppServices(null,{}, {}, {}, {_,_->},true,true)) {
                    AmbulandoTheme {if(show.value)GoalsScreen(model)}
                }
            }
            compose.waitUntil(2000){compose.onAllNodesWithText("Available local goal").fetchSemanticsNodes().isNotEmpty()}
            val cold=SystemClock.elapsedRealtime()-start
            compose.onNodeWithText("Available local goal").assertIsDisplayed()
            compose.onNodeWithTag("goals.new").assertIsEnabled()
            Assert.assertFalse(release.isCompleted)
            val evidence=File(base.filesDir,"goals-perf-evidence").also{it.mkdirs()}
            val rows=mutableListOf("coldMs=$cold requests=${requests.get()} remoteReleased=false")
            repeat(6) {entry ->
                compose.runOnIdle{show.value=false}
                compose.waitForIdle()
                val opened=SystemClock.elapsedRealtime()
                compose.runOnIdle{show.value=true}
                compose.waitUntil(1500){compose.onAllNodesWithText("Available local goal").fetchSemanticsNodes().isNotEmpty()}
                val elapsed=SystemClock.elapsedRealtime()-opened
                var mainResponded=false
                val responseStart=SystemClock.elapsedRealtime()
                instrumentation.runOnMainSync{mainResponded=true}
                val responseMs=SystemClock.elapsedRealtime()-responseStart
                Assert.assertTrue(mainResponded)
                compose.onNodeWithTag("goals.new").assertIsEnabled()
                rows+="warm=${entry+1} usableMs=$elapsed mainResponseMs=$responseMs requests=${requests.get()}"
            }
            instrumentation.uiAutomation.takeScreenshot().let {bitmap ->
                File(evidence,"available-during-stalled-refresh.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
            }
            runBlocking{model.store.writer.markAccessRemoved(model.workspace!!.id,AccessTarget.File(own.id))}
            compose.waitUntil(2500){compose.onAllNodesWithText("Available local goal").fetchSemanticsNodes().isEmpty()}
            Assert.assertFalse(release.isCompleted)
            File(evidence,"entry-timings.txt").writeText(rows.joinToString("\n"))
            rows.forEach{println("NATIVE_GOALS_ENTRY $it")}
        } finally {
            tower.requestGate=null;release.complete(Unit)
            compose.runOnUiThread{(AppModel::class.java.getDeclaredField("viewModelScope").apply{isAccessible=true}.get(model) as CoroutineScope).cancel()}
            runBlocking{model.runtimes.close()};model.sharedEngine.close();model.catalog.close()
            root.deleteRecursively()
        }
    }
}

// Model the existing discovery response for the isolated sample server only.
internal fun standardGoalFixtureState(request: HttpRequest): HttpResponse? {
    val path = "${SampleHosts.ORIGIN}/api/v4/flightdeck-pg/workspaces/${SampleIds.STUDIO}/sync-encryption"
    return if (request.method == "GET" && request.url == path)
        HttpResponse(200, """{"enabled":false,"epoch":null}""".toByteArray())
    else null
}
