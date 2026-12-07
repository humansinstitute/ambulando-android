package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.TypedInboxPackage.Resolution
import studio.otherstuff.ambulando.core.transport.TowerJson

class TypedInboxPackageTest {
    private val pkg = TypedInboxPackage.bundled()
    private val profile = pkg.profiles.single()
    private val human = setOf("capture_items", "capture_selections", "capture_handoffs", "inbox_bindings")
    private val producer = setOf("capture_preparations", "capture_proposals", "proposal_options")
    private val manifest = TowerJson.parseToJsonElement(profile.manifestJson).jsonObject
    private fun policy(table: String) = manifest.getValue("tables").jsonObject.getValue(table).jsonObject.getValue("policy").jsonObject

    @Test fun theOneProfileExtendsExactlyTheInstalledDeckManifestAndVerifiesItsDigest() {
        assertEquals(3L, profile.version)
        assertEquals("45e24eefaab6f24fc589305d70531112219c2b22a18248d0bbec7d05f65900ab", profile.sha256)
        assertEquals(2L, profile.base.version); assertEquals("a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf", profile.base.sha256)
    }

    @Test fun resolutionNeverGuessesAnInstalledState() {
        assertTrue(pkg.resolve(2, profile.base.sha256!!) is Resolution.Install)
        assertTrue(pkg.resolve(3, profile.sha256) is Resolution.Current)
        assertTrue(pkg.resolve(1, "2aa33c758776e0cbf3c77a102ea17495b07646085f37901ce30e0a67aec9fe91") is Resolution.Unsupported)
        assertTrue(pkg.resolve(2, "f".repeat(64)) is Resolution.Unsupported)
        assertTrue(pkg.resolve(3, "f".repeat(64)) is Resolution.Unsupported)
    }

    @Test fun humanAndProducerTablesUseDifferentRegisteredChannelPermissions() {
        val verbs = manifest.getValue("verbs").jsonObject.mapValues { it.value.jsonPrimitive.content }
        assertEquals("channel.read", verbs["ambulando.inbox_read"]); assertEquals("channel.write", verbs["ambulando.inbox_human"]); assertEquals("comment.create", verbs["ambulando.inbox_producer"])
        for (t in human) policy(t).filterKeys { it != "mode" && it != "read" }.values.forEach { assertEquals(t, "ambulando.inbox_human", it.jsonPrimitive.content) }
        for (t in producer) policy(t).filterKeys { it != "mode" && it != "read" }.values.forEach { assertEquals(t, "ambulando.inbox_producer", it.jsonPrimitive.content) }
        for (t in human + producer) { assertEquals("container", policy(t)["mode"]!!.jsonPrimitive.content); assertEquals("ambulando.inbox_read", policy(t)["read"]!!.jsonPrimitive.content) }
        assertEquals((human + producer), pkg.tables.toSet())
    }

    @Test fun proposalsOptionsAndSelectionsAreAppendOnlyAndOneChoicePerGenerationIsUnique() {
        fun table(t: String) = manifest.getValue("tables").jsonObject.getValue(t).jsonObject
        for (t in listOf("capture_proposals", "proposal_options", "capture_selections")) assertEquals(t, "IH", table(t)["profile"]!!.jsonPrimitive.content)
        assertTrue(table("capture_selections").getValue("unique").jsonArray.any { u -> u.jsonArray.map { it.jsonPrimitive.content } == listOf("capture_item_id", "processing_generation") })
        assertTrue(table("capture_selections").getValue("unique").jsonArray.any { u -> u.jsonArray.map { it.jsonPrimitive.content } == listOf("operation_id") })
        // The typed grammar cannot express these; they must not be silently promised.
        for (t in human + producer) { assertNull(table(t)["revision_history"]); assertTrue((table(t)["foreign_keys"]?.jsonArray ?: kotlinx.serialization.json.JsonArray(emptyList())).none { fk -> fk.jsonObject["same_creator"] != null || fk.jsonObject["table"]!!.jsonPrimitive.content in setOf("messages", "threads") }) }
    }

    @Test fun grantBundlesKeepProducerVerbsOffTheOwnerAndHumanVerbsOffTheChiefOfStaff() {
        assertFalse("comment.create" in pkg.ownerPermissions)
        assertTrue(setOf("channel.read", "channel.write", "channel.manage", "channel.grants.manage").all { it in pkg.ownerPermissions })
        assertEquals(setOf("channel.read", "comment.create", "channel.grants.read"), pkg.chiefOfStaffPermissions)
        assertTrue(pkg.chiefOfStaffPermissions.intersect(setOf("channel.write", "channel.manage", "channel.grants.manage", "channel.grant")).isEmpty())
    }

    @Test fun aTamperedProfileFailsItsDigest() {
        val tampered = javaClass.classLoader!!.getResourceAsStream("app-schema/ambulando-typed-inbox-v1.json")!!.bufferedReader().readText().replace("\"channel.write\"", "\"doc.write\"")
        assertThrows(IllegalArgumentException::class.java) { TypedInboxPackage.parse(tampered) }
    }
}
