package studio.otherstuff.ambulando.app

import android.app.Application
import studio.otherstuff.ambulando.app.background.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.OkHttpTransport
import studio.otherstuff.ambulando.core.workspaces.RuntimeEnvironment
import studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntimes

/** WorkManager never resumes an interactive signing session after process death. */
class AmbulandoApplication : Application(), BackgroundHost {
    override fun onCreate() {
        super.onCreate()
        studio.otherstuff.ambulando.core.transport.LocalStages.observer = { event ->
            android.util.Log.i("AmbulandoStages", "${event.sequence} ${event.operation} ${event.parent} ${event.elapsedMillis} ${event.stage.name} ${event.result.name}")
        }
        // Workspace sync encryption: sealed keys and the sticky "this workspace is encrypted" marks live in no-backup storage, bound to the
        // device's Keystore. Configured before any sync, send or background refresh can touch a workspace.
        val wsenc = java.io.File(noBackupFilesDir, "wsenc")
        studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.configure(studio.otherstuff.ambulando.app.security.KeystoreWorkspaceKeyStore(java.io.File(wsenc, "keys")))
        studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.configure(studio.otherstuff.ambulando.app.security.KeystoreEncryptedWorkspaceMarks(java.io.File(wsenc, "marks.bin")))
        if (!BuildConfig.GRANDPARENT_CHAT) push.createChannel() // Before automatic FCM background presentation.
    }
    val push by lazy { studio.otherstuff.ambulando.app.push.AndroidPush(this) }
    var activeModel: AppModel? = null; private set
    private val models = mutableMapOf<Boolean, AppModel>()
    /** One session owner per storage environment for the process, including time granted to WorkManager. */
    fun model(environment: AppEnvironment, restoreInteractiveIdentity: Boolean = true): AppModel = models.getOrPut(environment.isSample) { AppModel(environment, this, restoreInteractiveIdentity = restoreInteractiveIdentity) }.also { activeModel = it }
    override suspend fun backgroundEntryPoint(): BackgroundEntryPoint {
        activeModel?.takeUnless { it.environment.isSample }?.let { return it }
        return object : BackgroundEntryPoint {
            /** A window with no screen: the same runtimes and rotation as the app, read-only unless the identity is unlocked in memory. */
            private suspend fun <T> withRuntimes(block: suspend (BackgroundRefresher) -> T): T {
                val environment = AppEnvironment.Production(this@AmbulandoApplication)
                val identity = environment.identityService()
                identity.loadBackgroundRead()
                val base = environment.storeFile.parentFile!!
                val catalog = LocalStore(base)
                val engine = SyncEngine(maxConcurrent = 4, reservedForeground = 1, maxPerGroup = 3)
                val transport = OkHttpTransport()
                val runtimes = WorkspaceRuntimes(catalog, WorkspaceStorePool(catalog, java.io.File(base, "Workspaces")), foreground = false) { hook ->
                    RuntimeEnvironment(engine, identity, transport, studio.otherstuff.ambulando.core.transport.OkHttpEventStreamTransport(), null,
                        java.io.File(environment.baseDir, "attachments"), java.io.File(environment.baseDir, "uploads"), java.io.File(environment.baseDir, "composer-uploads"),
                        null, kotlinx.coroutines.Dispatchers.Default, hook)
                }
                try { return block(BackgroundRefresher(catalog, runtimes, identity)) }
                finally { engine.cancelAll(); runtimes.close(); engine.close(); catalog.close() }
            }
            override suspend fun backgroundRefresh(budgetMillis: Long): Boolean = withRuntimes { it.refresh(budgetMillis) }
            override suspend fun finishSending(budgetMillis: Long) = false
        }
    }
}
