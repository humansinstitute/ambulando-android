package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

class FreshCoreCommentProtocolTest {
    private val secret=ByteArray(32) {7}
    private val npub=NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
    private val app="npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5"
    private fun id(n:Int)="00000000-0000-4000-8000-"+n.toString().padStart(12,'0')
    private val boundary=WorkspaceBoundary("https://fixture.invalid",npub,app,id(1))
    @Test fun maxLengthQuotedUnicodeBodyIsNotDuplicatedOrTruncatedInDetachedProof()=runBlocking {
        val token="@[Fixture](mention:person:$npub)"
        val segment="\\\"λ🙂"
        val prefix=token+segment.repeat((32768-token.length)/segment.length)
        val body=prefix+"x".repeat(32768-prefix.length)
        assertEquals(32768,body.length)
        val metadata=FreshCoreCommentProtocol.prepare(boundary,"doc_comments",id(2),id(3),id(4),"1",body,jsonObjectOf("extension" to "preserved"),null,EventSigner {NostrKeys.sign(it,secret)})
        assertFalse(metadata.obj(FreshCoreCommentProtocol.KEY)!!.obj("event")!!.containsKey("content"))
        assertTrue(metadata.toString().length<4096)
        assertEquals("preserved",metadata.string("extension"))
        val row=jsonObjectOf("workspace_id" to boundary.workspaceId,"id" to id(4),"container_id" to id(3),"doc_id" to id(2),"row_version" to "1","created_by_actor_id" to id(5),"updated_by_actor_id" to id(5),"body" to body,"metadata_json" to metadata.toString())
        val verified=FreshCoreCommentProtocol.verify(boundary,"doc_comments",row,npub)
        assertEquals(body,verified.event.content);assertEquals(npub,verified.mentions.single().string("npub"))
        for(bad in listOf(JsonObject(row+("body" to JsonPrimitive(body.dropLast(1)))),JsonObject(row+("row_version" to JsonPrimitive("2"))),JsonObject(row+("container_id" to JsonPrimitive(id(7)))))) {
            try {FreshCoreCommentProtocol.verify(boundary,"doc_comments",bad,npub);fail("changed body/authority/context must fail")}
            catch(_:TowerError.Malformed) {}
        }
        val managerKey=ByteArray(32) {8};val manager=NostrKeys.npub(NostrKeys.publicKeyHex(managerKey))!!
        val edited=FreshCoreCommentProtocol.prepare(boundary.copy(signerNpub=manager),"doc_comments",id(2),id(3),id(4),"2",body,metadata,null,EventSigner {NostrKeys.sign(it,managerKey)})
        val managerRow=JsonObject(row+jsonObjectOf("updated_by_actor_id" to id(6),"row_version" to "2","metadata_json" to edited.toString()))
        assertEquals(manager,FreshCoreCommentProtocol.verify(boundary,"doc_comments",managerRow,manager).actorNpub)
        assertEquals(id(5),managerRow.string("created_by_actor_id"))
        try {FreshCoreCommentProtocol.verify(boundary,"doc_comments",row,manager);fail("old author proof cannot represent manager editor")}
        catch(_:TowerError.Malformed) {}
        assertFalse(FreshCoreCommentProtocol.normalize("Manager edit",metadata,null).containsKey(FreshCoreCommentProtocol.KEY))
    }
    @Test fun invisibleStructuredRecipientAndMetadataOverflowFailBeforeSigning()=runBlocking {
        var signed=false
        val signer=EventSigner {signed=true;NostrKeys.sign(it,secret)}
        try {FreshCoreCommentProtocol.prepare(boundary,"task_comments",id(2),id(3),id(4),"1","No mention",JsonObject(emptyMap()),JsonArray(listOf(jsonObjectOf("type" to "person","npub" to npub,"label" to "Fixture"))),signer);fail("invisible mention")}
        catch(_:TowerError.Http) {}
        assertFalse(signed)
        try {FreshCoreCommentProtocol.prepare(boundary,"file_comments",id(2),id(3),id(4),"1","Body",jsonObjectOf("extension" to "x".repeat(32768)),null,signer);fail("metadata overflow")}
        catch(error:TowerError.Http) {assertEquals(422,error.status)}
        assertFalse(signed)
    }
    @Test fun unsupportedAgentExecutionIsExplicitBeforeSigning()=runBlocking {
        var signed=false
        val body="@[Agent](mention:agent:$npub)"
        try {FreshCoreCommentProtocol.prepare(boundary,"task_comments",id(2),id(3),id(4),"1",body,JsonObject(emptyMap()),null,EventSigner {signed=true;NostrKeys.sign(it,secret)});fail("No agent comment dispatcher")}
        catch(error:TowerError.Http) {assertEquals("fresh_agent_comment_execution_unavailable",error.code)}
        assertFalse(signed)
        val outcome=studio.otherstuff.ambulando.core.sync.WriteSender.classify(422,jsonObjectOf("code" to "fresh_agent_comment_execution_unavailable").toString().toByteArray(),0,"post comment")
        assertTrue(outcome is studio.otherstuff.ambulando.core.sync.WriteOutcome.Permanent)
        assertTrue((outcome as studio.otherstuff.ambulando.core.sync.WriteOutcome.Permanent).message.contains("Send the agent a channel message"))
    }

}
