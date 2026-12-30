package studio.otherstuff.ambulando.core.browser

import studio.otherstuff.ambulando.core.workspaces.InstalledSite
import java.util.UUID
import studio.otherstuff.ambulando.core.crypto.Nip44Self
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrKeys

class PrivateConsentTest {
    @Test fun explicitRenewalPreservesOnlyTheSameInstallationAndAuthority() {
        val manifest = SiteManifest(1, "Garden", "garden.ambulando", emptyList())
        val key = NostrKeys.publicKeyHex(ByteArray(32) { 3 })
        val old = InstalledSite("b","f","c","s",1,"d",10,manifest,"install", NostrKeys.npub(key))
        val next = old.copy(revision = 2, digest = "new")
        assertFalse(next.copy(versionAuthor = null).canRenewApprovalsFrom(old.copy(versionAuthor = null)))
        assertFalse(next.copy(versionAuthor = "different").canRenewApprovalsFrom(old))
        val grant = NIP07Grant("https://garden.ambulando", key, "sign:1", old.approvalScope)
        val broker = NIP07Broker(false, publicKey = { key }, signer = { error("unexpected") }, grants = setOf(grant))
        for (bad in listOf(old, next.copy(installation="other"), next.copy(boundary="other"),
            next.copy(file="other"), next.copy(manifest=manifest.copy(origins=listOf("https://other.org"))))) {
            assertFalse(bad.canRenewApprovalsFrom(old))
        }
        broker.renewInstallation(old, next)
        assertEquals(setOf(grant.copy(scope = next.approvalScope)), broker.grants)
        broker.revokeInstallation(next.approvalScope)
        assertTrue(broker.grants.isEmpty())
    }

    @Test fun installedPeerRejectsReusableDecisionsOutsideUi() = runBlocking {
        val own = NostrKeys.publicKeyHex(ByteArray(32) { 3 })
        val peer = NostrKeys.publicKeyHex(ByteArray(32) { 4 })
        val manifest = SiteManifest(1, "Garden", "garden.ambulando", listOf("https://api.example.org"))
        val ctx = NIP07Context(UUID.randomUUID(), 1, "https://garden.ambulando", manifest, "a".repeat(64))
        var calls = 0
        val broker = NIP07Broker(false, publicKey = { own }, signer = { error("unexpected signing") },
            cipher = { _, _, _, _ -> calls++; "unexpected" })
        val payload = Nip44Self.encrypt(ByteArray(32) { 4 }, "private", requireNotNull(Hex.decode(own)))
        val params = buildJsonObject { put("pubkey", peer); put("text", payload) }
        val decisions = NIP07Decision.Window.entries.map { NIP07Decision.Allow(false, it) } +
            listOf(NIP07Decision.Allow(true), NIP07Decision.Allow(false, until = Long.MAX_VALUE - 1))
        for (method in listOf("nip44.encrypt", "nip44.decrypt")) {
            for (decision in decisions) {
                val reply = async(start = CoroutineStart.UNDISPATCHED) {
                    broker.handle(method, params, ctx) { true }
                }
                broker.resolve(requireNotNull(broker.current).id, decision)
                assertEquals("$method $decision", NIP07Result.Failure(NIP07Error.Denied), reply.await())
                assertEquals(0, calls)
            }
        }
    }

    @Test fun installedPeerRequiresFreshConsentInBothDirections() = runBlocking {
        val a = ByteArray(32) { 3 }
        val b = ByteArray(32) { 4 }
        val manifest = SiteManifest(1, "Garden", "garden.ambulando", listOf("https://api.example.org"))
        val ctx = NIP07Context(UUID.randomUUID(), 1, "https://garden.ambulando", manifest, "a".repeat(64))
        var calls = 0
        fun broker(secret: ByteArray) = NIP07Broker(false, publicKey = { NostrKeys.publicKeyHex(secret) },
            signer = { error("unexpected signing") }, cipher = { own, peer, text, decrypt ->
                calls++
                assertEquals(NostrKeys.publicKeyHex(secret), own)
                val key = requireNotNull(Hex.decode(peer))
                if (decrypt) Nip44Self.decrypt(secret, text, key) else Nip44Self.encrypt(secret, text, key)
            })
        val sender = broker(a)
        val receiver = broker(b)
        suspend fun request(site: NIP07Broker, target: ByteArray, text: String, decrypt: Boolean,
                            decision: NIP07Decision?, peer: Boolean = true): String? {
            val key = NostrKeys.publicKeyHex(target)
            val params = buildJsonObject { put("pubkey", key); put("text", text) }
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                site.handle(if (decrypt) "nip44.decrypt" else "nip44.encrypt", params, ctx) { true }
            }
            if (decision != null) {
                val prompt = requireNotNull(site.current)
                assertEquals(peer, prompt.installedPeer)
                assertEquals(NIP07Prompt.Kind.Cipher(key, decrypt), prompt.kind)
                site.resolve(prompt.id, decision)
            } else assertNull(site.current)
            val reply = result.await()
            if (decision is NIP07Decision.Deny) {
                assertEquals(NIP07Result.Failure(NIP07Error.Denied), reply)
                return null
            }
            return ((reply as NIP07Result.Success).value as NIP07Reply.Text).text
        }
        val once = NIP07Decision.Allow(false)
        val deny = NIP07Decision.Deny(false)
        val self = request(sender, a, "sync", false, NIP07Decision.Allow(true), false)!!
        assertEquals("sync", request(sender, a, self, true, once, false))
        request(sender, b, "share", false, deny)
        assertEquals(2, calls)
        val sealed = request(sender, b, "share", false, once)!!
        request(receiver, a, sealed, true, deny)
        assertEquals(3, calls)
        assertEquals("share", request(receiver, a, sealed, true, once))
        request(receiver, a, sealed, true, deny)
        request(sender, a, "sync", false, null)
        assertEquals(5, calls)
    }

    @Test fun rememberedBrowserAuthorityNeverTransfersToPrivateApps() = runBlocking {
        val secret = ByteArray(32) { 3 }
        val own = NostrKeys.publicKeyHex(secret)
        val manifest = SiteManifest(1,"Garden","garden.ambulando",listOf("https://api.example.org"))
        val context = NIP07Context(UUID.randomUUID(),1,"https://garden.ambulando",manifest)
        val broker = NIP07Broker(false,mapOf(context.origin to NIP07SitePermission.ALLOWED),
            { own },{ NostrKeys.sign(it,secret) },cipher = { _,peer,_,_ -> check(peer == own); "result" },
            grants = setOf(NIP07Grant(context.origin,own,"encrypt"),NIP07Grant(context.origin,own,"sign:27235")))
        fun params(peer: String) = buildJsonObject { put("pubkey",peer); put("text","private") }
        fun event(url: String) = Json.parseToJsonElement("""{"kind":27235,"content":"","tags":[["u","$url"],["method","GET"]]}""")
        val blocked = async(start = CoroutineStart.UNDISPATCHED) {
            broker.handle("nip44.encrypt", params("02".repeat(32)), context) { true }
        }
        broker.resolve(requireNotNull(broker.current).id, NIP07Decision.Deny(false))
        assertEquals(NIP07Result.Failure(NIP07Error.Denied), blocked.await())
        assertTrue(broker.handle("signEvent",event("https://other.example.org"),context) { true } is NIP07Result.Failure)
        assertNull(broker.current)
        repeat(2) {
            for ((method,body) in listOf("getPublicKey" to null,"nip44.encrypt" to params(own),
                "signEvent" to event("https://api.example.org/me"))) {
                val response = async { broker.handle(method,body,context) { true } }
                yield()
                val question = requireNotNull(broker.current)
                broker.resolve(question.id,NIP07Decision.Allow(true))
                assertTrue(response.await() is NIP07Result.Success)
            }
        }
    }

    @Test fun hourDeadline() = checkWindow(NIP07Decision.Window.HOUR, 3_600_000L)
    @Test fun dayDeadline() = checkWindow(NIP07Decision.Window.DAY, 86_400_000L)
    @Test fun weekDeadline() = checkWindow(NIP07Decision.Window.WEEK, 604_800_000L)

    private fun checkWindow(window: NIP07Decision.Window, duration: Long) = runBlocking {
        val secret = ByteArray(32) { 3 }
        val own = NostrKeys.publicKeyHex(secret)
        var active = own
        val manifest = SiteManifest(1,"Garden","garden.ambulando",listOf("https://api.example.org"))
        val ctx = NIP07Context(UUID.randomUUID(),1,"https://garden.ambulando",manifest,"a".repeat(64))
        var disk = ""
        var clock = 100L
        fun restart() = NIP07Broker(false, publicKey = { active }, signer = { NostrKeys.sign(it,secret) },
            cipher = { _,_,_,_ -> "result" }, grants = NIP07Grants.decode(disk),
            persistGrants = { disk = NIP07Grants.encode(it) }, elapsed = { clock })
        var broker = restart()
        fun sign(kind: Int = 1, context: NIP07Context = ctx) = async(start = CoroutineStart.UNDISPATCHED) {
            broker.handle("signEvent",Json.parseToJsonElement("""{"kind":$kind,"content":"test","tags":[]}"""),context) { true }
        }
        fun answer(decision: NIP07Decision) = broker.resolve(requireNotNull(broker.current).id,decision)
        val first = sign()
        val next = sign()
        val different = sign(2)
        answer(NIP07Decision.Allow(true))
        assertTrue(first.await() is NIP07Result.Success)
        assertTrue(next.await() is NIP07Result.Success)
        answer(NIP07Decision.Deny(false))
        assertTrue(different.await() is NIP07Result.Failure)
        broker = restart()
        assertTrue(sign().await() is NIP07Result.Success)
        val other = sign(context = ctx.copy(scope = "b".repeat(64)))
        answer(NIP07Decision.Deny(false))
        assertTrue(other.await() is NIP07Result.Failure)
        val request = sign(2)
        val queued = sign(3)
        answer(NIP07Decision.Allow(false, window))
        assertTrue(request.await() is NIP07Result.Success)
        assertTrue(queued.await() is NIP07Result.Success)
        val bad = Json.parseToJsonElement("""{"kind":27235,"content":"","tags":[["u","https://other.org"]]}""")
        assertTrue(broker.handle("signEvent",bad,ctx) { true } is NIP07Result.Failure)
        val peer = buildJsonObject { put("pubkey","02".repeat(32)); put("text","private") }
        val blocked = async(start = CoroutineStart.UNDISPATCHED) {
            broker.handle("nip44.encrypt", peer, ctx) { true }
        }
        answer(NIP07Decision.Deny(false))
        assertEquals(NIP07Result.Failure(NIP07Error.Denied), blocked.await())
        assertEquals(duration, broker.remaining(ctx.scope!!))
        val isolated = sign(4, ctx.copy(scope = "b".repeat(64)))
        answer(NIP07Decision.Deny(false))
        assertTrue(isolated.await() is NIP07Result.Failure)
        active = NostrKeys.publicKeyHex(ByteArray(32) { 4 })
        val switched = sign(4)
        answer(NIP07Decision.Deny(false))
        assertTrue(switched.await() is NIP07Result.Failure)
        active = own
        assertTrue(sign(4, ctx.copy(origin = "https://other.ambulando")).await() is NIP07Result.Failure)
        clock += duration - 1
        assertTrue(sign(4).await() is NIP07Result.Success)
        assertEquals(1L, broker.remaining(ctx.scope!!))
        clock++
        assertEquals(0L, broker.remaining(ctx.scope!!))
        val expired = sign(4)
        answer(NIP07Decision.Allow(false, window))
        assertTrue(expired.await() is NIP07Result.Success)
        assertEquals(0L, restart().remaining(ctx.scope!!))
        broker.setLocked(true)
        broker.setLocked(false)
        assertEquals(0L, broker.remaining(ctx.scope!!))
        broker.revokeInstallation(ctx.scope!!)
        broker = restart()
        val revoked = sign()
        answer(NIP07Decision.Deny(false))
        assertTrue(revoked.await() is NIP07Result.Failure)
    }

    @Test fun failedRevokeCancelsOnlyItsInstallationAndCanRetry() = runBlocking {
        val own = NostrKeys.publicKeyHex(ByteArray(32) { 3 })
        val manifest = SiteManifest(1,"Garden","garden.ambulando",emptyList())
        val page = NIP07Context(UUID.randomUUID(),1,"https://garden.ambulando",manifest,"a".repeat(64))
        val other = page.copy(tabId = UUID.randomUUID(), scope = "b".repeat(64))
        var fail = true
        val broker = NIP07Broker(false, publicKey = { own }, signer = { error("unused") },
            grants = setOf(NIP07Grant(page.origin,own,"encrypt",page.scope)),
            persistGrants = { check(!fail) })
        fun connect(context: NIP07Context) = async(start = CoroutineStart.UNDISPATCHED) {
            broker.handle("getPublicKey",null,context) { true }
        }
        val cancelled = connect(page)
        val independent = connect(other)
        broker.revokeInstallation(page.scope!!)
        assertTrue(cancelled.await() is NIP07Result.Failure)
        assertTrue(broker.grants.isEmpty())
        assertEquals(setOf(page.scope), broker.unsavedRevocations)
        assertEquals(other,broker.current!!.context)
        broker.resolve(broker.current!!.id,NIP07Decision.Allow(false))
        assertTrue(independent.await() is NIP07Result.Success)
        fail = false
        broker.revokeInstallation(page.scope!!)
        assertTrue(broker.unsavedRevocations.isEmpty())
    }

    @Test fun expiredDuringSigningDiscardsResult() = runBlocking {
        val secret = ByteArray(32) { 3 }
        val own = NostrKeys.publicKeyHex(secret)
        var elapsed = 0L
        val site = SiteManifest(1,"Garden","garden.ambulando",emptyList())
        val page = NIP07Context(UUID.randomUUID(),1,"https://garden.ambulando",site,"a".repeat(64))
        val broker = NIP07Broker(false, publicKey = { own }, signer = {
            elapsed = 604_800_000
            NostrKeys.sign(it,secret)
        }, elapsed = { elapsed })
        val connect = async(start = CoroutineStart.UNDISPATCHED) { broker.handle("getPublicKey",null,page) { true } }
        broker.resolve(broker.current!!.id,NIP07Decision.Allow(false, NIP07Decision.Window.WEEK))
        assertTrue(connect.await() is NIP07Result.Success)
        val event = Json.parseToJsonElement("""{"kind":1,"tags":[],"content":"fixture"}""")
        assertTrue(broker.handle("signEvent",event,page) { true } is NIP07Result.Failure)
        assertNull(broker.current)
    }

    @Test fun privateCipherTypesAccountAndOriginStaySeparate() = runBlocking {
        var own = NostrKeys.publicKeyHex(ByteArray(32) { 3 })
        val site = SiteManifest(1,"Garden","garden.ambulando",emptyList())
        val page = NIP07Context(UUID.randomUUID(),1,"https://garden.ambulando",site,"a".repeat(64))
        val broker = NIP07Broker(false, publicKey = { own }, signer = { error("unused") },
            cipher = { _,_,_,_ -> "result" })
        fun request(method: String, ctx: NIP07Context = page) = async(start = CoroutineStart.UNDISPATCHED) {
            val params = buildJsonObject { put("pubkey",own); put("text","x".repeat(132)) }
            broker.handle(method,params,ctx) { true }
        }
        val encrypt = request("nip44.encrypt")
        broker.resolve(broker.current!!.id,NIP07Decision.Allow(true))
        assertTrue(encrypt.await() is NIP07Result.Success)
        assertTrue(request("nip44.encrypt").await() is NIP07Result.Success)
        val decrypt = request("nip44.decrypt")
        broker.resolve(broker.current!!.id,NIP07Decision.Deny(false))
        assertTrue(decrypt.await() is NIP07Result.Failure)
        assertTrue(request("nip44.encrypt",page.copy(origin = "https://other.ambulando")).await() is NIP07Result.Failure)
        own = NostrKeys.publicKeyHex(ByteArray(32) { 4 })
        val switched = request("nip44.encrypt")
        broker.resolve(broker.current!!.id,NIP07Decision.Deny(false))
        assertTrue(switched.await() is NIP07Result.Failure)
    }
}
