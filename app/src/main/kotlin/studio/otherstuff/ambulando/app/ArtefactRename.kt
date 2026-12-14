package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.ArtefactType
import studio.otherstuff.ambulando.core.surfaces.artefactFile
import studio.otherstuff.ambulando.core.transport.*

private fun ArtefactEntry.editable(): Boolean = when (this) {
    is ArtefactEntry.Document -> doc.rowVersion > 0 && !doc.accessRemoved && !doc.archived && doc.raw.bool("can_write") != false && doc.raw.bool("can_edit") != false
    is ArtefactEntry.Artefact -> file.rowVersion > 0 && !file.accessRemoved && !file.archived && file.raw.bool("can_write") != false
}

@Composable internal fun RenameMenu(entry: ArtefactEntry, rename: ((ArtefactEntry) -> Unit)?) {
    if (rename == null || !entry.editable()) return
    var expanded by remember(entry.id) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.testTag("artefacts.row.menu")) {
            Icon(Icons.Outlined.MoreHoriz, "More actions for ${entry.title}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem(text = { Text("Rename") }, onClick = { expanded = false; rename(entry) })
        }
    }
}

@Composable internal fun RenameArtefactDialog(model: AppModel, entry: ArtefactEntry, close: () -> Unit) {
    val runtime = model.active ?: return
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(entry.title) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var stale by remember { mutableStateOf(false) }
    val invalid = when {
        name.isBlank() -> "Enter a title."
        entry is ArtefactEntry.Artefact && ArtefactType.of(entry.file.copy(displayName = name.trim())) != ArtefactType.of(entry.file) ->
            "Keep the original file extension so this artefact can still open."
        else -> null
    }
    AlertDialog(onDismissRequest = { if (!saving) close() }, title = { Text("Rename artefact") },
        text = {
            OutlinedTextField(name, { name = it; if (!stale) error = null }, label = { Text("Title") },
                singleLine = true, enabled = !saving, modifier = Modifier.testTag("artefacts.rename.title"),
                isError = invalid != null || error != null, supportingText = { (invalid ?: error)?.let { Text(it) } })
        },
        dismissButton = { TextButton(onClick = close, enabled = !saving) { Text("Cancel") } },
        confirmButton = {
            TextButton(enabled = !saving && !stale && invalid == null && name.trim() != entry.title, onClick = {
                saving = true
                scope.launch {
                    try {
                        check(model.active === runtime)
                        model.renameEntry(entry, name.trim())
                        close()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = if (e is LeaseError.Held) "Another editor is using this document. Try again after they finish."
                        else when ((e as? TowerError.Http)?.status) {
                            409, 412 -> {
                                stale = true
                                "This item changed or is being edited. Cancel and reopen Rename to review the latest title."
                            }
                            403 -> "You don’t have permission to rename this item."
                            else -> "Couldn’t confirm the rename. Check your connection and the latest title."
                        }
                    } finally { saving = false }
                }
            }) { Text(if (saving) "Saving…" else "Save") }
        })
}

private suspend fun AppModel.renameEntry(entry: ArtefactEntry, name: String) {
    val owner = requireNotNull(active)
    val w = owner.workspace
    val api = towerAPI(owner.connection)
    owner.engine.perform("rename-artefact:${w.id}:${entry.id}") {
        check(entry.editable() && !w.accessRemoved && !owner.store.reader.isChannelAccessRemoved(w.id, entry.channelId))
        owner.sync.identity.requireReader(owner.connection.signerNpub)
        // Refresh only the conflicting row. Never rebase or replay the user's edit.
        suspend fun <T> save(write: suspend () -> T, read: suspend () -> T, persist: suspend (T) -> Unit) {
            val result = try { write() } catch (e: TowerError.Http) {
                if (e.status == 409 || e.status == 412) runCatching { persist(read()) }
                throw e
            }
            persist(result)
        }
        when (entry) {
            is ArtefactEntry.Document -> {
                require(entry.doc.workspaceId == w.id)
                save({ api.renameDocument(w.appNpub, entry.doc, name) }, { api.doc(w.id, w.appNpub, entry.id) }) {
                    owner.store.writer.upsertDocs(w.id, listOf(it))
                }
            }
            is ArtefactEntry.Artefact -> {
                require(entry.file.workspaceId == w.id)
                save({ api.renameArtefact(w.appNpub, entry.file, name) }, { api.artefactFile(w.id, w.appNpub, entry.file.id) }) {
                    owner.store.writer.upsertFiles(w.id, listOf(it))
                }
            }
        }
    }
}
