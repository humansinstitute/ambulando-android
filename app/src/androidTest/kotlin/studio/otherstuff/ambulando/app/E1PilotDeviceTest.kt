package studio.otherstuff.ambulando.app

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.e1.PilotSection

/** Run only on a dedicated test fork with an explicitly supplied private fixture in its own sandbox. */
@RunWith(AndroidJUnit4::class)
class E1PilotDeviceTest {
    @Test fun pilot() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(BuildConfig.TEST_FORK && args.getString("e1Synthetic") == "yes")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AmbulandoApplication
        val env = AppEnvironment.Production(app)
        val model = app.model(env)
        val file = File(env.baseDir, "synthetic-invite")
        val marker = File(env.baseDir, "synthetic-account")
        runBlocking {
            val identity = model.identity
            val pin = "583164"
            if (!marker.exists()) {
                check(file.isFile && identity.state() == IdentityState.None)
                val state = identity.createIdentity(pin)
                marker.writeText(requireNotNull(state.npub))
            }
            if (identity.state() !is IdentityState.Unlocked && !identity.resumeSession()) identity.unlock(pin)
            val npub = marker.readText()
            check(identity.state().npub == npub)
            pilot(model, npub).use { session ->
                if (!session.resume()) {
                    session.join(file.readText())
                    check(file.delete())
                }
                if (args.getString("flush") == "yes") {
                    try { session.flush() }
                    catch (e: studio.otherstuff.ambulando.core.transport.TowerError.Http) {
                        error("HTTP ${e.status} " + e.code?.takeIf { it.matches(Regex("[a-z_]{1,60}")) })
                    }
                }
                val local = args.getString("local") == "yes"
                if (!local) session.catchUp()
                val channel = session.channels(local).first()
                val failures = mutableListOf<String>()
                for (section in PilotSection.entries) {
                    try {
                        val start = android.os.SystemClock.elapsedRealtime()
                        val rows = session.read(channel, section, local)
                        check(rows.isNotEmpty())
                        if (section != PilotSection.Chat) check(rows.all { it.title.isNotBlank() })
                        println("E1 $section verified ${rows.size} in ${android.os.SystemClock.elapsedRealtime()-start}ms")
                        if (args.getString("web") == "yes" && section != PilotSection.Chat) {
                            val target = rows.single { it.body.contains("Synthetic web edit") }
                            if (args.getString("queue") == "yes") {
                                check(local)
                                session.enqueue(channel, section, "Android offline edit", target.body, target)
                            }
                            if (args.getString("confirm") == "yes") check(target.title == "Android offline edit")
                        }
                        if (args.getString("verify") == "yes") {
                            val target = rows.single { it.body.contains("Synthetic Android revision") }
                            if (section != PilotSection.Chat) check(target.title == "Android interop test")
                            if (args.getString("edit") == "yes" && section != PilotSection.Chat) {
                                session.enqueue(channel, section, "Android edited", target.body, target)
                                session.flush()
                                check(session.read(channel, section, false).any { it.id == target.id && it.title == "Android edited" })
                            }
                        }
                        if (args.getString("create") == "yes") {
                            session.enqueue(channel, section, "Android interop test", "Synthetic Android revision", null)
                            session.flush()
                            check(session.read(channel, section, false).any { it.body.contains("Synthetic Android revision") })
                        }
                    } catch (error: Exception) {
                        val frame = error.stackTrace.firstOrNull { it.className.contains(".e1.") }
                        val http = (error as? studio.otherstuff.ambulando.core.transport.TowerError.Http)?.status
                        failures += "$section $http ${error.javaClass.simpleName} ${frame?.fileName} ${frame?.lineNumber}"
                    }
                }
                check(failures.isEmpty()) { failures.joinToString() }
                if (args.getString("lock") == "yes") {
                    identity.lock()
                    check(runCatching { session.read(channel, PilotSection.Chat, true) }.isFailure)
                    check(!env.identityService().resumeSession())
                }
            }
        }
    }
}
