package studio.otherstuff.ambulando.core.inbox

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.TypedInboxPackage
import studio.otherstuff.ambulando.core.management.contextPrompt
import studio.otherstuff.ambulando.core.management.metadata
import studio.otherstuff.ambulando.core.transport.ChannelRecord
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.ScopeRecord
import studio.otherstuff.ambulando.core.transport.jsonObjectOf

class TypedInboxSpaceTest {
    private val pkg = TypedInboxPackage.bundled()
    private val ws = "00000000-0000-4000-8000-000000000001"
    private fun npub(n: Int) = studio.otherstuff.ambulando.core.support.TestKeys.syntheticNpub(n)
    private val me = MemberRecord(ws, "a0000000-0000-4000-8000-000000000001", npub(0x11), "human", "Pete")
    private val rick = MemberRecord(ws, "a0000000-0000-4000-8000-000000000002", npub(0x12), "agent", "Rick")
    private val bob = MemberRecord(ws, "a0000000-0000-4000-8000-000000000003", npub(0x13), "agent", "Bob")
    private val human = MemberRecord(ws, "a0000000-0000-4000-8000-000000000004", npub(0x14), "human", "Ann")
    private val creatorDefault = setOf("channel.read", "channel.write", "channel.manage", "channel.grants.read", "channel.grants.manage", "comment.create", "task.create")

    private fun space(port: MemoryTypedInboxPort) = TypedInboxSpace(port, me.npub, pkg.ownerPermissions, pkg.chiefOfStaffPermissions)

    @Test fun provisioningCreatesAPrivateChannelWhoseGrantsAreExactlyTheReviewedOnes() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me); val state = space(port).ensure(rick.npub) as TypedInboxSpaceState.Ready
        val g = port.grants.getValue(state.channel.id)
        assertEquals(pkg.ownerPermissions, g[me.actorId]); assertEquals(pkg.chiefOfStaffPermissions, g[rick.actorId]); assertEquals(setOf(me.actorId, rick.actorId), g.keys)
        assertFalse("comment.create" in g.getValue(me.actorId)); assertTrue(g.getValue(rick.actorId).none { it in setOf("channel.write", "channel.manage", "channel.grants.manage") })
        assertEquals(rick.actorId, state.cosActorId)
    }

    @Test fun ensureIsIdempotentAndNeverCreatesASecondChannelOrScope() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me); val s = space(port)
        s.ensure(rick.npub); val writes = port.writes.size; s.ensure(rick.npub); s.ensure(rick.npub)
        assertEquals(1, port.channels.size); assertEquals(1, port.scopes.size); assertEquals(writes, port.writes.size)
    }

    @Test fun reassignmentRemovesTheOldAgentAndGrantsOnlyTheNewOne() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick, bob), me); val s = space(port); s.ensure(rick.npub)
        val state = s.ensure(bob.npub) as TypedInboxSpaceState.Ready
        val g = port.grants.getValue(state.channel.id)
        assertNull(g[rick.actorId]); assertEquals(pkg.chiefOfStaffPermissions, g[bob.actorId]); assertEquals(bob.actorId, state.cosActorId)
        val unassigned = s.ensure(null) as TypedInboxSpaceState.Ready
        assertNull(unassigned.cosActorId); assertEquals(setOf(me.actorId), port.grants.getValue(state.channel.id).keys)
    }

    @Test fun aChannelSharedWithAnotherPersonOrAGroupIsRefusedAndNotRepaired() = runBlocking {
        val shared = MemoryTypedInboxPort(listOf(me, rick, human), me).also { it.foreign = mapOf(human.actorId to setOf("channel.read")) }
        assertTrue(space(shared).ensure(rick.npub) is TypedInboxSpaceState.Unsafe)
        assertTrue(shared.writes.none { it.contains(human.actorId) })
        val grouped = MemoryTypedInboxPort(listOf(me, rick), me).also { it.groupGrant = true }
        assertTrue(space(grouped).ensure(rick.npub) is TypedInboxSpaceState.Unsafe)
    }

    @Test fun anAgentHoldingAHumanVerbIsRepairedToTheReviewedBundleBeforeUse() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me); val s = space(port)
        val ready = s.ensure(rick.npub) as TypedInboxSpaceState.Ready
        port.grants.getValue(ready.channel.id)[rick.actorId] = setOf("channel.read", "channel.write", "comment.create")
        assertTrue(s.resolve() is TypedInboxSpaceState.Unsafe)
        assertTrue(s.ensure(rick.npub) is TypedInboxSpaceState.Ready)
        assertEquals(pkg.chiefOfStaffPermissions, port.grants.getValue(ready.channel.id)[rick.actorId])
    }

    @Test fun aChannelMerelyNamedInboxOrOwnedBySomeoneElseIsNeverAdopted() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick, human), human)
        val scope = port.createScope("Inbox", "")
        port.createChannel(scope.id, "Inbox", "", TypedInboxSpace.channelMetadata(human.npub), emptyMap())
        port.createChannel(scope.id, "Inbox", "", jsonObjectOf("system_key" to "other"), emptyMap())
        assertTrue(space(port).resolve() is TypedInboxSpaceState.NeedsProvision)
    }

    @Test fun aScopeNamedInboxThatAnotherMemberOwnsAndThisPersonCannotSeeDoesNotBlockProvisioning() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me).also { it.hiddenScopeNames = setOf("Inbox") }
        val state = space(port).ensure(rick.npub) as TypedInboxSpaceState.Ready
        assertTrue(port.scopes.single().name.startsWith("Inbox ("))
        assertTrue(TypedInboxSpace.isInboxScope(port.scopes.single())); assertEquals(state.channel.scopeId, port.scopes.single().id)
        assertEquals(1, port.channels.size); assertTrue(space(port).ensure(rick.npub) is TypedInboxSpaceState.Ready); assertEquals(1, port.scopes.size)
    }

    @Test fun theInboxChannelIsRecognisedByItsMarkerForKeepingItOutOfDeckActivity() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me); val ready = space(port).ensure(rick.npub) as TypedInboxSpaceState.Ready
        assertTrue(TypedInboxSpace.isAnyInboxChannel(ready.channel))
        val ordinary = port.createChannel(ready.channel.scopeId, "General", "", jsonObjectOf("system_key" to "other"), emptyMap())
        assertFalse(TypedInboxSpace.isAnyInboxChannel(ordinary))
    }

    @Test fun agentsOutsideTheWorkspaceCannotBeAssigned() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me)
        assertTrue(space(port).ensure(npub(0x77)) is TypedInboxSpaceState.Unsafe); assertTrue(port.writes.isEmpty())
    }

    private fun TypedInboxSpaceTest.prompt(c: ChannelRecord) = c.contextPrompt
    private fun legacyInbox(port: MemoryTypedInboxPort, metadata: JsonObject): ChannelRecord = runBlocking {
        val scope = port.createScope("Inbox", "Personal capture Inbox")
        port.createChannel(scope.id, "Inbox", "", metadata, mapOf(rick.actorId to pkg.chiefOfStaffPermissions)).also { port.grants.getValue(it.id)[me.actorId] = pkg.ownerPermissions }
    }

    @Test fun aNewInboxChannelIsProvisionedWithTheBundledDefaultInstructions() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me); val ready = space(port).ensure(rick.npub) as TypedInboxSpaceState.Ready
        assertEquals(TypedInboxChannelDefaults.bundled(), prompt(ready.channel))
        assertEquals("mention_then_continue", ready.channel.metadata.obj("agent_chat")?.string("activation"))
        assertFalse(port.writes.contains("prompt"))
    }

    @Test fun anExistingInboxWithAnEmptyDefaultIsRepairedOnceAndKeepsItsOtherMetadata() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me)
        val old = legacyInbox(port, jsonObjectOf("system_key" to TypedInboxSpace.CHANNEL_KEY, "personal_inbox" to jsonObjectOf("schema_version" to 1, "owner_npub" to me.npub), "agent_chat" to jsonObjectOf("enabled" to true, "context_prompt" to "", "activation" to "mention_then_continue")))
        val s = space(port); val ready = s.ensure(rick.npub) as TypedInboxSpaceState.Ready
        assertEquals(old.id, ready.channel.id); assertEquals(TypedInboxChannelDefaults.bundled(), prompt(ready.channel))
        assertTrue(TypedInboxSpace.isChannelOf(ready.channel, me.npub))
        s.ensure(rick.npub); assertEquals(1, port.writes.count { it == "prompt" })
    }

    @Test fun aSavedPromptIsNeverReplacedIncludingAnOwnerEdit() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me)
        legacyInbox(port, TypedInboxSpace.channelMetadata(me.npub, "Owner wrote this"))
        val ready = space(port).ensure(rick.npub) as TypedInboxSpaceState.Ready
        assertEquals("Owner wrote this", prompt(ready.channel)); assertFalse(port.writes.contains("prompt"))
    }

    @Test fun aPromptSavedBetweenTheReadAndTheWriteIsNotOverwritten() = runBlocking {
        val port = MemoryTypedInboxPort(listOf(me, rick), me)
        val old = legacyInbox(port, jsonObjectOf("system_key" to TypedInboxSpace.CHANNEL_KEY, "personal_inbox" to jsonObjectOf("schema_version" to 1, "owner_npub" to me.npub)))
        val racing = object : TypedInboxPort by port {
            var first = true
            override suspend fun channels(scopeId: String): List<ChannelRecord> {
                val listed = port.channels(scopeId)
                if (!first) return listed
                first = false
                port.saveContextPrompt(old, "Edited elsewhere"); return listed
            }
        }
        val ready = TypedInboxSpace(racing, me.npub, pkg.ownerPermissions, pkg.chiefOfStaffPermissions).ensure(rick.npub) as TypedInboxSpaceState.Ready
        assertEquals("Edited elsewhere", prompt(ready.channel)); assertEquals(1, port.writes.count { it == "prompt" })
    }

    @Test fun theBundledDefaultsFitTowersLimitAndMatchTheReviewedAutopilotDocument() {
        val text = TypedInboxChannelDefaults.bundled()
        assertTrue(text.length <= TypedInboxChannelDefaults.MAX_CHARACTERS)
        val bytes = javaClass.classLoader!!.getResourceAsStream("inbox/inbox-channel-defaults.md")!!.readBytes()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("d6ff02fe691532207409cdb98ee6527e98012a7610e91cb14bd0751f85cbb975", digest)
        assertTrue(text.contains("45e24eefaab6f24fc589305d70531112219c2b22a18248d0bbec7d05f65900ab"))
    }
}
