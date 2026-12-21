package studio.otherstuff.ambulando.core.agentconfig

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.TowerJson

/**
 * Consumes the shared cross-client vectors (sol `tests/fixtures/agents-channel/vectors.json`, copied verbatim):
 * chain selection, status selection and access rules. Every client must produce exactly these outcomes.
 */
class AgentSharedVectorsTest {
    private val v = TowerJson.parseToJsonElement(javaClass.classLoader!!.getResourceAsStream("agents/shared-vectors.json")!!.bufferedReader().readText()).jsonObject
    private fun JsonObject.s(k: String) = getValue(k).jsonPrimitive.content
    private fun JsonObject.ids(k: String) = getValue(k).jsonArray.map { it.jsonPrimitive.content }

    /** An NStack row as the engine returns it: the vector row plus its `agent_id` column. */
    private fun edition(row: JsonObject): AgentEdition? {
        val agentId = row.getValue("payload").jsonObject["agent_id"] ?: return null
        return runCatching { AgentEdition.parse(JsonObject(row + ("agent_id" to agentId))) }.getOrNull()
    }

    private fun authority(c: JsonObject): AgentAuthority {
        val owner = c.s("owner_id")
        val delegates = c.ids("delegates")
        return AgentAuthority(owner, delegates.toSet(),
            memberActorIds = (delegates + owner).toSet())
    }

    @Test fun contractIsTheCurrentDraft() {
        assertTrue(v.s("contract"), v.s("contract").startsWith("ambulando-agents-r3 draft 5") && v.s("contract").contains("selection draft 3"))
    }

    @Test fun chainSelectionMatchesEveryVector() {
        val cases = v.getValue("selection").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 13)
        for (c in cases) {
            val name = c.s("name")
            val editions = c.getValue("editions").jsonArray.mapNotNull { edition(it.jsonObject) }
            val applied = c.s("applied_edition_id").ifEmpty { null }
            val chain = AgentConfigProjection.requestedEdition(editions, authority(c), c.s("agent_id"), applied)
            val e = c.getValue("expected").jsonObject
            assertEquals("$name edition", e.s("edition"), chain.requested?.id ?: "")
            assertEquals("$name path", e.ids("path"), chain.path.map { it.id })
            assertEquals("$name rejected", e.ids("rejected").sorted(), chain.rejected.map { it.id }.sorted())
            assertEquals("$name conflicts", e.getValue("conflicts").jsonArray.map { it.jsonObject.let { x -> Triple(x.s("id"), x.s("base_edition_id"), x.s("winner_id")) } },
                chain.conflicts.map { Triple(it.id, it.baseEditionId ?: "", it.winnerId) })
            assertEquals("$name ignored", e.ids("ignored").sorted(), chain.ignored.map { it.id }.sorted())
            assertEquals("$name baseline", e.s("baseline"), chain.baseline?.id ?: "")
            val next = e.getValue("next").jsonObject
            val agent = RemoteAgent(c.s("agent_id"), chain, null, null, null)
            assertEquals("$name next base", next.s("base_edition_id"), chain.head?.id ?: "")
            assertEquals("$name next revision", next.getValue("revision_no").jsonPrimitive.int, agent.nextRevisionNo)
        }
    }

    @Test fun statusSelectionMatchesEveryVector() {
        for (c in v.getValue("status_selection").jsonArray.map { it.jsonObject }) {
            val rows = c.getValue("rows").jsonArray.mapNotNull { runCatching { AgentStatus.parse(it.jsonObject) }.getOrNull() }
            val chosen = AgentConfigProjection.currentStatus(rows, AgentAuthority(c.s("owner_id"), emptySet(), memberActorIds = setOf(c.s("owner_id"))), c.s("agent_id"))
            val expected = c.getValue("expected").let { if (it is JsonObject) it.s("id") else it.jsonPrimitive.content }
            assertEquals(c.s("name"), expected, chosen?.id ?: "")
        }
    }

    @Test fun accessRulesMatchEveryVector() {
        val base = AgentSettings("Researcher", AgentHarness.CLAUDE_CODE, "", emptyList(), AgentInternet.OFF, emptyList(), "1")
        fun settings(o: JsonObject) = base.copy(internet = AgentInternet.from(o.s("internet"))!!,
            folders = o.getValue("folders").jsonArray.map { f -> AgentFolder.of(f.jsonObject.s("path"), AgentFolderMode.from(f.jsonObject.s("mode"))!!) },
            instructors = o.ids("instructors")).also { it.validate() }
        for (c in v.getValue("access_rules").jsonArray.map { it.jsonObject }) {
            val outcome = try {
                (settings(c.getValue("next").jsonObject).widens(settings(c.getValue("applied").jsonObject)).isNotEmpty()).toString()
            } catch (_: AgentConfigException) { "invalid" }
            val expected = c.getValue("expected").jsonPrimitive.let { it.booleanOrNull?.toString() ?: it.content }
            assertEquals(c.s("name"), expected, outcome)
        }
    }

    @Test fun expansionVectorsStillHold() {
        val base = AgentSettings("Researcher", AgentHarness.CLAUDE_CODE, "", emptyList(), AgentInternet.OFF, emptyList(), "1")
        for (c in v.getValue("expands_access").jsonArray.map { it.jsonObject }) {
            fun s(o: JsonObject) = base.copy(internet = AgentInternet.from(o.s("internet"))!!,
                folders = o.getValue("folders").jsonArray.map { f -> AgentFolder.of(f.jsonObject.s("path"), AgentFolderMode.from(f.jsonObject.s("mode"))!!) },
                instructors = (o["instructors"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty())
            assertEquals(c.s("name"), c.getValue("expands").jsonPrimitive.content.toBoolean(), s(c.getValue("next").jsonObject).widens(s(c.getValue("applied").jsonObject)).isNotEmpty())
        }
    }

    @Test fun delegatesMatchEveryVector() {
        val cases = v.getValue("delegates").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 7)
        for (c in cases) {
            val members = (c["members"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet()
            val grants = c.getValue("grants").jsonArray.mapNotNull { g ->
                val row = JsonObject(g.jsonObject.filterValues { it !is kotlinx.serialization.json.JsonNull })
                runCatching { AgentGrant.parse(row) }.getOrNull()
            }
            val auth = AgentAuthority(c.s("owner_id"), grants.filter { it.createdByActorId == c.s("owner_id") && it.canRead && it.canWrite }.map { it.granteeActorId }.toSet(), memberActorIds = members)
            val expected = c.getValue("expected")
            // sol throws without a member set ("error"); Android fails closed the same way: nobody is a delegate.
            if (expected is JsonPrimitive) { assertEquals(c.s("name"), "error", expected.content); assertTrue(c.s("name"), members == null && auth.delegates.isEmpty()) }
            else assertEquals(c.s("name"), c.ids("expected").sorted(), auth.delegates.sorted())
        }
    }

    @Test fun consentDedupMatchesEveryVector() {
        val cases = v.getValue("consent_dedup").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 10)
        for (c in cases) {
            val kept = studio.otherstuff.ambulando.core.routines.RoutineTriggerConsent.dedupe(c.getValue("consents").jsonArray.map { it.jsonObject })
            assertEquals(c.s("name"), c.ids("expected"), kept.map { it.s("id") })
        }
    }
}
