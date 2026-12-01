package studio.otherstuff.ambulando.core.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Upgrading a device that already holds view states: the rows stay, and they read as "this Tower keeps no inbox state" until Tower says so. */
class InboxStateMigrationTest {
    @Test fun anExistingViewStateKeepsItsPositionAndHasNoInboxStateAfterTheUpgrade() {
        val db = SqlConnection.memory()
        try {
            Schema.migrate(db, Schema.migrations.filter { it.version < 11 })
            db.run(
                """INSERT INTO view_states(workspace_id, resource_type, resource_id, activity_version, viewed_activity_version, row_version, updated_at)
                   VALUES('w1','task','t1',5,3,2,'2026-12-01T00:00:00Z')""",
            )
            Schema.migrate(db)
            assertEquals(Schema.VERSION, db.userVersion)
            assertEquals(3L, db.longValue("SELECT viewed_activity_version FROM view_states WHERE resource_id = 't1'"))
            assertNull("no inbox state is invented", db.textValue("SELECT inbox_version FROM view_states WHERE resource_id = 't1'"))
            assertEquals(0L, db.longValue("SELECT inbox_dismissed FROM view_states WHERE resource_id = 't1'"))
            assertEquals(0L, db.longValue("SELECT inbox_local FROM view_states WHERE resource_id = 't1'"))
        } finally { db.close() }
    }
}
