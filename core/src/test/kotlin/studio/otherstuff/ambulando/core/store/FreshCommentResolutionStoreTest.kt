package studio.otherstuff.ambulando.core.store

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.*
import java.nio.file.Files

class FreshCommentResolutionStoreTest {
    @Test fun outOfOrderComponentsSurviveSqliteReopen()=runBlocking {
        val directory=Files.createTempDirectory("fresh-comment-status").toFile()
        val w="00000000-0000-4000-8000-000000000001"
        val doc="00000000-0000-4000-8000-000000000002"
        val id="00000000-0000-4000-8000-000000000003"
        fun row(body:String,bodyVersion:Long,status:String,statusVersion:Long)=CommentRecord.parse(jsonObjectOf("workspace_id" to w,"id" to id,"doc_id" to doc,"body" to body,"row_version" to bodyVersion,"created_at" to "2026-01-01T00:00:00Z","updated_at" to "2026-01-01T00:00:00Z","status_row_version" to statusVersion.toString(),"metadata" to jsonObjectOf("comment_status" to status)),CommentRecord.Parent.DOC)
        try {
            LocalStore(directory).use {store->
                store.writer.upsertComments(w,listOf(row("New authored body",4,"open",1)))
                store.writer.upsertComments(w,listOf(row("Old authored body",3,"resolved",2)))
                val merged=store.reader.comments(w,CommentRecord.Parent.DOC,doc).single()
                assertEquals("New authored body",merged.body);assertEquals(4L,merged.rowVersion);assertEquals("resolved",merged.status);assertEquals(2L,merged.statusRowVersion)
            }
            LocalStore(directory).use {store->
                store.writer.upsertComments(w,listOf(row("Newest authored body",5,"open",1)))
                val merged=store.reader.comments(w,CommentRecord.Parent.DOC,doc).single()
                assertEquals("Newest authored body",merged.body);assertEquals(5L,merged.rowVersion);assertEquals("resolved",merged.status);assertEquals(2L,merged.statusRowVersion)
                store.writer.upsertComments(w,listOf(row("Old authored body",3,"open",1)))
                assertEquals(merged,store.reader.comments(w,CommentRecord.Parent.DOC,doc).single())
            }
        } finally {directory.deleteRecursively()}
    }
}
