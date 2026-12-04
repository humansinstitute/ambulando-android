package studio.otherstuff.ambulando.core.surfaces

import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.*

class FreshFileCommentMergeTest {
    @Test fun bodyAndResolutionAdvanceIndependentlyWithoutPermissionResurrection() {
        val row=FileCommentRecord.parse(jsonObjectOf("id" to "00000000-0000-4000-8000-000000000001","workspace_id" to "00000000-0000-4000-8000-000000000002","file_id" to "00000000-0000-4000-8000-000000000003","file_version_id" to "00000000-0000-4000-8000-000000000004","created_by_actor_id" to "00000000-0000-4000-8000-000000000005","body" to "new body","row_version" to 3,"comment_status" to "open","status_row_version" to "1","can_edit" to true))!!
        fun list(r:FileCommentRecord)=FileCommentList(r.fileId,r.fileVersionId,FileCommentPermissions(),listOf(r),null,false)
        val delayed=row.copy(body="old body",rowVersion=2,commentStatus="resolved",statusRowVersion=2,canEdit=false)
        val merged=mergeFreshFileComments(list(row),list(delayed)).comments.single()
        assertEquals("new body",merged.body);assertEquals(3,merged.rowVersion)
        assertEquals("resolved",merged.commentStatus);assertEquals(2L,merged.statusRowVersion);assertFalse(merged.canEdit)
        val newerBody=row.copy(body="newest body",rowVersion=4,statusRowVersion=1)
        val next=mergeFreshFileComments(list(merged),list(newerBody)).comments.single()
        assertEquals("newest body",next.body);assertEquals("resolved",next.commentStatus);assertEquals(2L,next.statusRowVersion)
        assertTrue(mergeFreshFileComments(list(next),list(next).copy(comments=emptyList())).comments.isEmpty())
        assertEquals(delayed.copy(statusRowVersion=null),mergeFreshFileComments(list(row),list(delayed.copy(statusRowVersion=null))).comments.single())
    }
}
