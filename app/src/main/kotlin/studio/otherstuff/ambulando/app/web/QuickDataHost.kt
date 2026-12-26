package studio.otherstuff.ambulando.app.web

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun quickDataPort(model: AppModel, file: FileRecord, version: String): QuickDataPort? {
    val runtime = model.active ?: return null
    val workspace = runtime.workspace
    val boundary = runtime.boundary
    val assets = LocalContext.current.assets
    var port by remember(runtime, file.id, version) { mutableStateOf<QuickDataPort?>(null) }
    LaunchedEffect(runtime, file.id, version) {
        val current = model.typedSession(boundary)
        val closed = AtomicBoolean()
        suspend fun valid() = !closed.get() && current() &&
            EncryptedWorkspaceGuard.isResolved(boundary.origin, workspace.id) &&
            !EncryptedWorkspaceGuard.isEncrypted(boundary.origin, workspace.id)
        try {
            port = withContext(Dispatchers.IO) {
                require(file.workspaceId == workspace.id && !file.archived && current())
                require(model.isTypedWorkspace(workspace, boundary))
                val actor = runtime.store.reader.members(workspace.id).single { it.npub == boundary.signerNpub }.actorId
                val api = model.fileNappletAPI(runtime.connection).forTypedSession(model.typedSigner(boundary), ::valid)
                val delegate = model.coreSetupTransport()
                val transport = object : HttpTransport {
                    override suspend fun send(request: HttpRequest): HttpResponse =
                        runtime.sync.genericNappletRead(file.id) {
                            require(valid())
                            runtime.store.reader.withArtefactAccess(workspace, file.id, { !closed.get() && model.active === runtime }) {
                                if (request.url.endsWith("/capabilities")) {
                                    val base = TowerAPI.base(workspace.id)
                                    val me = parseJsonObject(api.client.request(path = "$base/me", appNpub = workspace.appNpub), "me")
                                    val identity = requireNotNull(me.obj("identity"))
                                    val self = requireNotNull(me.obj("actor"))
                                    require(identity.string("workspace_id") == workspace.id && identity.string("app_npub") == workspace.appNpub)
                                    require(self.string("npub") == boundary.signerNpub && (self.string("actor_id") ?: self.string("id")) == actor)
                                } else {
                                    val fresh = api.artefactFile(workspace.id, workspace.appNpub, file.id)
                                    require(!fresh.archived && fresh.channelId == file.channelId && ArtefactType.of(fresh) == ArtefactType.HTML)
                                    require(api.genericNappletHead(workspace.id, workspace.appNpub, file.id).currentVersionId == version)
                                }
                                require(valid())
                                delegate.send(request).also { require(valid()) }
                            }
                        }
                }
                val client = TowerClient(TowerOrigin(boundary.origin), transport, model.typedSigner(boundary)).guardedBy(::valid)
                val tables = TypedInboxTables(client, workspace.id, workspace.appNpub, 11)
                val store = QuickDataStore(tables, file.channelId, file.id, actor)
                fun script(name: String) = assets.open(name).bufferedReader().use { it.readText() }
                val executor = Executors.newSingleThreadExecutor()
                QuickDataPort(QuickDataBridge(store, actor), executor, {
                    closed.set(true)
                    executor.shutdownNow()
                }, script("quick-data-bootstrap.js"), script("quick-data.js"))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            closed.set(true)
        }
    }
    return port
}
