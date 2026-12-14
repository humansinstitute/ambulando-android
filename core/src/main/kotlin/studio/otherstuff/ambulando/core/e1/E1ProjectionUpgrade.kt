package studio.otherstuff.ambulando.core.e1

import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.state

/**
 * Build 166's cold background reader could persist wire records and host previews.
 * Run once before exposing this partition. Keep versions, ACL flags, local edits,
 * verified rows and queues. Only affected message channels need history replay.
 */
suspend fun LocalStore.prepareEncryptedProjection(workspaceId: String) {
    val key = "e1.projection.167:$workspaceId"
    if (reader.state(key) != null) return
    writer.write {
        val wire = """workspace_id = ? AND instr(raw, '"e1":') > 0 AND json_type(raw,'$.metadata.e1') = 'object'"""
        val pending = """{"metadata":{"e1_rev":{"state":"unavailable"}}}"""
        db.run("""DELETE FROM channel_sync WHERE workspace_id = ? AND channel_id IN
            (SELECT channel_id FROM messages WHERE $wire)""", workspaceId, workspaceId)
        db.run("UPDATE messages SET body = '', sender_label = NULL, raw = ? WHERE $wire", pending, workspaceId)
        db.run("UPDATE tasks SET title = '', description = NULL, raw = ? WHERE $wire", pending, workspaceId)
        db.run("UPDATE docs SET title = '', summary = NULL, body_text = NULL, raw = ? WHERE $wire", pending, workspaceId)
        db.run("""UPDATE threads SET title = NULL, latest = NULL, raw = ?
            WHERE workspace_id = ? AND COALESCE(json_extract(raw,'$.metadata.e1_sanitized'),0) != 1""",
            """{"metadata":{"e1_sanitized":true}}""", workspaceId)
        db.run("INSERT OR IGNORE INTO app_state(key,value) VALUES(?, '1')", key)
    }
}
