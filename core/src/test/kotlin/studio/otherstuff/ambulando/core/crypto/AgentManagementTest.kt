package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.surfaces.*
import java.time.Instant
import java.util.UUID

class AgentManagementTest {
    private val event = Json.decodeFromString<NostrEvent>(
        javaClass.getResource("/agents/management-swift.json")!!.readText())
    private val target = ManagementTarget("https://agents.invalid",
        "1b84c5567b126440995d3ed5aaba0565d71e1834604819ff9c17f5e9d5dd078f", "a".repeat(64),
        "4d4b6cd1361032ca9bd2aeb9d900aa4d45d9ead80ac9423374c451a7254d0766",
        "11111111-1111-4111-8111-111111111111", "npub1fixture")

    @Test fun subscriptionRequiresMatchingAppAndSignedHostState() {
        val id = UUID.randomUUID().toString()
        val add = AgentControl("enrolWorkspace", id)
        val remove = AgentControl("revokeWorkspace", id)
        val legacy = AgentRuntime("enabled", "online", "1", "42", "local", "", "", "off",
            0, 1, false, false, false, false, emptyList(), emptyList(), emptyList(), emptyMap())
        val home = legacy.copy(workspaces = listOf(target.workspace))
        val both = home.copy(workspaces = listOf(target.workspace, id))
        assertFalse(add.allowed(legacy, target))
        assertFalse(remove.reflectedBy(legacy))
        assertTrue(add.allowed(home, target))
        assertFalse(add.allowed(both, target))
        assertTrue(add.reflectedBy(both))
        assertTrue(remove.allowed(both, target))
        assertTrue(remove.reflectedBy(home))
        assertFalse(remove.copy(argument = target.workspace).allowed(home, target))
        assertFalse(add.inScope(target.app, setOf(id to "other")))
        assertTrue(add.inScope(target.app, setOf(id to target.app)))
        assertThrows(IllegalArgumentException::class.java) { add.copy(argument = "invalid") }
    }

    @Test fun swiftWorkspaceSnapshotSurvivesSwitchToWorkspaceWithoutMembership() {
        // Swift ManagementProfile.content() with a ManagementRuntime encoded by JSONEncoder.
        val content = javaClass.getResource("/agents/management-swift-workspaces.json")!!.readText().trim()
        fun verify(body: String) = RuntimeWire.verify(NostrKeys.sign(
            NostrEventTemplate(event.kind, event.tags, body, event.createdAt), ByteArray(32) { 2 }),
            target, "1", true)
        val runtime = verify(content).runtime!!
        assertEquals(listOf(target.workspace, "22222222-2222-4222-8222-222222222222"), runtime.workspaces)
        // A host-local reservation must never appear as a completed mailbox update.
        val fields = Json.parseToJsonElement(content).jsonArray.toMutableList()
        val report = Json.parseToJsonElement(fields[15].jsonPrimitive.content).jsonObject
        fields[15] = JsonPrimitive(JsonObject(report + ("workspaceAuthorization" to JsonPrimitive("a".repeat(64)))).toString())
        assertThrows(IllegalArgumentException::class.java) { verify(JsonArray(fields).toString()) }
        val agent = OwnedAgent(target.agent, null, emptyList(), emptySet())
        val directory = AgentDirectory.merge(listOf(agent), emptyList(), emptyList(), true)
        for (filter in listOf(AgentFilter.ALL, AgentFilter.MINE)) {
            val row = AgentDirectory.visible(directory, filter, "").single()
            assertFalse(row.inWorkspace)
            assertTrue(AgentSection.ACCESS in row.sections())
        }
    }

    @Test fun swiftProfileRequiresExactScopeSignatureSequenceAndAge() {
        fun read(e: NostrEvent = event, scope: ManagementTarget = target, previous: Long = 1,
                 age: Long = 1, revision: Long = 2, snapshot: Boolean = false) =
            ManagementProfile.verify(e, scope, snapshot, revision, previous, event.createdAt + age)
        assertEquals("Ada", read().edit.name)
        assertEquals("Test", read(age = 86400).edit.instructions)
        listOf(target.copy(host = "c".repeat(64)), target.copy(agent = "d".repeat(64)),
            target.copy(owner = "e".repeat(64)), target.copy(workspace = "other"),
            target.copy(origin = "https://other.invalid"), target.copy(app = "other")).forEach {
            assertThrows(IllegalArgumentException::class.java) { read(scope = it) }
        }
        assertThrows(IllegalArgumentException::class.java) { read(event.copy(content = event.content.replace("Ada", "Eve"))) }
        assertThrows(IllegalArgumentException::class.java) { read(previous = 2) }
        assertThrows(IllegalArgumentException::class.java) { read(revision = 3) }
        assertThrows(IllegalArgumentException::class.java) { read(age = 86401) }
        assertThrows(IllegalArgumentException::class.java) { read(age = -1) }
        assertThrows(IllegalArgumentException::class.java) { read(snapshot = true) }
    }

    @Test fun onlyAnAgentReceiptForTheRequestedValuesConfirmsApply() {
        val command = ManagementProfile.verify(event, target, false, 2, 1, event.createdAt + 1)
        fun receipt(status: String = "applied", name: String = "Ada", signer: Byte = 2,
                    request: String = command.request): ManagementProfile {
            val body = event.content.replace("profile", "snapshot").replace("pending", status)
                .replace("Ada", name).replace(command.request, request)
            val signed = NostrKeys.sign(NostrEventTemplate(event.kind, event.tags, body, event.createdAt + 1),
                ByteArray(32) { signer })
            return ManagementProfile.verify(signed, target, true, 2, 1, event.createdAt + 2)
        }
        assertTrue(receipt().confirms(command))
        assertFalse(receipt("conflict").confirms(command))
        assertFalse(receipt("rejected").confirms(command))
        assertFalse(receipt(name = "Eve").confirms(command))
        assertFalse(receipt(request = UUID.randomUUID().toString()).confirms(command))
        assertThrows(IllegalArgumentException::class.java) { receipt(signer = 1) }
    }

    @Test fun encryptedCommandRoundTripsThroughPrivateRecords() = runBlocking {
        val root = tempDir()
        try {
            val identity = makeIdentity(directory = root)
            val scope = target.copy(owner = identity.publicKeyHex())
            val server = PrivateRecordsFixture(scope.owner)
            val channel = AgentChannel(root, scope.origin, scope.owner, AgentSlots.V3, identity, server) { true }
            val profile = OwnedAgentEdit(scope.host, scope.agent, "b".repeat(64), "Ada", "", "", "private instruction")
            val request = UUID.randomUUID()
            val item = ManagementProfile.seal(identity, scope, profile, "", 1, request)
            assertNotNull(channel.put(item))
            assertNull(channel.put(item))
            val saved = channel.fetch().single()
            assertFalse(saved.ciphertext.contains(profile.instructions))
            val verified = ManagementProfile.open(identity, scope, saved, false, 0, Instant.now().epochSecond)
            assertEquals(request.toString(), verified.request)
            assertEquals(profile.instructions, verified.edit.instructions)
        } finally { root.deleteRecursively() }
    }

    private fun swift(name: String) = Json.decodeFromString<NostrEvent>(
        javaClass.getResource("/agents/management-swift-$name.json")!!.readText())

    @Test fun swiftSnapshotAndReceiptHaveIndependentSequence() {
        val command = ManagementProfile.verify(event, target, false, 2, 1, event.createdAt)
        val online = ManagementProfile.verify(swift("snapshot"), target, true, 1, 0, event.createdAt)
        val applied = ManagementProfile.verify(swift("receipt"), target, true, 2, online.revision, event.createdAt + 1)
        assertFalse(online.confirms(command))
        assertTrue(applied.confirms(command))
        assertThrows(IllegalArgumentException::class.java) {
            ManagementProfile.verify(swift("receipt"), target, true, 2, applied.revision, event.createdAt + 1)
        }
    }

    @Test fun signedEditorSurvivesRestartRevocationLostReplyAndReplay() = runBlocking {
        val root = tempDir()
        try {
            val identity = makeIdentity(directory = root)
            val owner = identity.publicKeyHex()
            val server = PrivateRecordsFixture(owner)
            var enabled = true
            fun client() = OwnedAgents(root, target.origin, owner, identity, server, {
                if (enabled) setOf(target.workspace to target.app) else emptySet()
            }) { true }
            val key = AgentSlots.host(target.host, target.agent)
            val v2 = AgentChannel(root, target.origin, owner, AgentSlots.V2, identity, server) { true }
            v2.put(v2.seal(AgentRecord(1, owner, key, "1", target.host, target.agent, "Legacy", "", "", "",
                "a".repeat(64), "online", "", "Home")))
            val space = server.space(AgentSlots.V3)
            suspend fun publish(name: String, revision: Long, request: String = "") {
                val body = swift(name).content.replace(target.owner, owner)
                    .replace("22222222-2222-4222-8222-222222222222", request)
                val signed = NostrKeys.sign(NostrEventTemplate(event.kind, event.tags, body, Instant.now().epochSecond),
                    ByteArray(32) { 2 })
                space[key] = server.item(key, revision, identity.nip44(owner, owner, signed.toJson(), false))
            }
            publish("snapshot", 1)
            val old = space.getValue(key)
            val first = client()
            first.sync()
            val row = first.read().single()
            assertEquals("Old", row.profile!!.name)
            server.online = false
            assertTrue(runCatching { first.save(row, row.edit("Ada", "", "", "password=private")) }.isFailure)
            first.save(row, row.edit("Ada", "Ada", "Hello", "Test"))
            val resumed = client()
            assertTrue(resumed.read().single().queued)
            server.online = true
            enabled = false
            assertTrue(runCatching { resumed.sync() }.isFailure)
            assertEquals(1, server.puts.size)
            enabled = true
            server.loseNextReply = true
            assertTrue(runCatching { resumed.sync() }.isFailure)
            resumed.sync()
            val waiting = resumed.read().single()
            assertEquals(ProfileState.PENDING, waiting.state)
            assertFalse(waiting.queued)
            assertEquals(2, server.puts.size)
            publish("receipt", 2, waiting.managed!!.command!!.request)
            resumed.sync()
            assertEquals(ProfileState.UP_TO_DATE, resumed.read().single().state)
            val runtimeKey = RuntimeWire.snapshotKey(target)
            val runtime = AgentRuntime("running", "online", "1", "42", "local", "small", "pi", "off",
                0, 1, true, false, true, true, listOf("pi"), listOf(NostrKeys.npub(owner)!!),
                listOf("waiting"), mapOf("/safe" to "read_write"))
            suspend fun report(rev: Long, request: String = "") {
                val fields = listOf("runtime") + target.copy(owner = owner).fields + listOf(rev.toString(),
                    "d".repeat(64), request, if (request.isEmpty()) "online" else "applied",
                    "", "", "", Json.encodeToString(if (request.isEmpty()) runtime else runtime.copy(automatic = false)), "")
                val signed = NostrKeys.sign(NostrEventTemplate(event.kind, event.tags,
                    JsonArray(fields.map(::JsonPrimitive)).toString(), Instant.now().epochSecond), ByteArray(32) { 2 })
                space[runtimeKey] = server.item(runtimeKey, rev, identity.nip44(owner, owner, signed.toJson(), false))
            }
            report(1)
            resumed.sync()
            val opened = resumed.read().single()
            assertEquals(runtime, opened.runtime)
            val destination = UUID.randomUUID().toString()
            val original = opened.managed!!.runtime!!
            val route = original.copy(snapshot = original.snapshot.copy(
                runtime = runtime.copy(workspaces = listOf(target.workspace))))
            val enrol = AgentControl("enrolWorkspace", destination)
            val sealed = RuntimeWire.seal(identity, route, enrol)
            assertEquals(enrol, RuntimeWire.open(identity, route.target, sealed, false).control)
            assertTrue(runCatching {
                RuntimeWire.open(identity, route.target.copy(workspace = destination), sealed, false)
            }.isFailure)
            listOf(AgentControl("cli", "unknown"), AgentControl("removeAuthor", NostrKeys.npub(owner)!!),
                AgentControl("folder", "remove", "/other")).forEach {
                assertTrue(runCatching { resumed.control(opened, it) }.isFailure)
            }
            resumed.control(opened, AgentControl("ask"))
            val restart = client()
            val queued = restart.read().single().managed!!.runtime!!
            assertEquals(ProfileState.FAILED, queued.copy(now = queued.command!!.signedAt + 181).state)
            restart.sync()
            restart.sync()
            assertEquals(ProfileState.PENDING, restart.read().single().runtimeState)
            assertEquals(1L, server.revision(AgentSlots.V3, RuntimeWire.commandKey(target.agent)))
            report(2, queued.command.request)
            restart.sync()
            val applied = restart.read().single()
            assertEquals(ProfileState.UP_TO_DATE, applied.runtimeState)
            assertFalse(applied.runtime!!.automatic)
            assertTrue(runCatching { restart.control(opened, AgentControl("stop")) }.isFailure)
            space[key] = old
            assertTrue(runCatching { resumed.sync() }.isFailure)
            assertEquals("Ada", resumed.read().single().profile!!.name)
        } finally { root.deleteRecursively() }
    }

    @Test fun runtimeActionsRequireExactArgumentsAndVerifiedReadback() {
        val author = NostrKeys.npub(NostrKeys.publicKeyHex(ByteArray(32) { 3 }))!!
        val before = AgentRuntime("enabled", "online", "1", "42", "managed_tinfoil", "small", "pi", "off",
            0, 1, false, false, true, true, listOf("pi"), listOf(NostrKeys.npub(target.owner)!!, author),
            emptyList(), mapOf("/safe" to "read_write"), listOf("small", "large"))
        val numes = before.copy(provider = "byo_numes", models = listOf("vendor/model:fast", "invalid model"))
        assertEquals(listOf("vendor/model:fast"), numes.selectableModels())
        val change = AgentControl("model", "vendor/model:fast")
        assertTrue(change.allowed(numes, target))
        assertFalse(change.allowed(numes.copy(provider = "unknown"), target))
        assertFalse(change.allowed(numes.copy(models = emptyList()), target))
        listOf(
            AgentControl("ask") to before,
            AgentControl("start") to before,
            AgentControl("stop") to before.copy(desired = "stopped"),
            AgentControl("internet", "24h") to before.copy(internet = "24h"),
            AgentControl("model", "large") to before.copy(model = "large"),
            AgentControl("cli", "pi") to before,
            AgentControl("removeAuthor", author) to before.copy(trusted = before.trusted.take(1)),
            AgentControl("folder", "remove", "/safe") to before.copy(folders = emptyMap()),
            AgentControl("folder", "read_only", "/safe") to before.copy(folders = mapOf("/safe" to "read_only")),
        ).forEach { (control, result) ->
            assertTrue(control.allowed(before, target))
            assertTrue(control.reflectedBy(result))
            if (result != before) assertFalse(control.reflectedBy(before))
        }
        val add = AgentControl("addAuthor", author)
        assertTrue(add.allowed(before.copy(trusted = before.trusted.take(1)), target))
        assertTrue(add.reflectedBy(before))
        assertFalse(add.allowed(before, target))
        assertFalse(AgentControl("addAuthor", NostrKeys.npub(target.agent)!!).allowed(before, target))
        val directory = AgentControl("defaultDirectory", subject = "/safe")
        val current = before.copy(defaultDirectory = "/old")
        assertFalse(directory.allowed(before, target))
        assertFalse(directory.allowed(current.copy(folders = mapOf("/safe" to "read_only")), target))
        assertTrue(directory.allowed(current, target))
        assertFalse(directory.reflectedBy(current))
        assertTrue(directory.reflectedBy(current.copy(defaultDirectory = "/safe")))
        val home = "/Users/" + "fixture"
        assertTrue(AgentControl("folder", "read_write", "$home/Project").allowed(before, target))
        listOf("$home/.keys", "$home/Library/Apps", "/etc").forEach {
            assertFalse(AgentControl("folder", "read_write", it).allowed(before, target))
        }
        assertFalse(AgentControl("model", "unlisted").allowed(before, target))
        listOf({ AgentControl("grant") }, { AgentControl("stop", "extra") },
            { AgentControl("internet", "unlimited") }, { AgentControl("folder", "remove", "/safe/../other") },
            { AgentControl("folder", "execute", "/safe") }).forEach {
            assertTrue(runCatching(it).isFailure)
        }
    }

    @Test fun swiftStopReceiptIsReadableButEmptyTrustCannotAuthorizeAnotherCommand() {
        val command = RuntimeWire.verify(swift("control"), target, "2", false)
        val report = RuntimeWire.verify(swift("runtime"), target, "2", true)
        val row = RuntimeRow(target, report, command, false, false, report.signedAt)
        assertEquals(AgentControl("stop"), command.control)
        assertEquals(ProfileState.UP_TO_DATE, row.state)
        assertFalse(row.editable)
        assertFalse(row.ownerBound)
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeWire.verify(swift("runtime"), target.copy(workspace = "other"), "2", true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeWire.verify(swift("control"), target, "3", false)
        }
    }
}
