package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import studio.otherstuff.ambulando.core.management.AdministrationRow

class AgentTrustGroupsTest {
    private fun group(id: String, members: List<String>, nested: List<String>) =
        AdministrationRow(id, id, "", emptyMap(), members.map {
            AdministrationRow(it, it, "", mapOf("npub" to it), emptyList(), JsonObject(emptyMap()), emptyList(), emptyMap())
        }, JsonObject(emptyMap()), nested, emptyMap())

    @Test fun resolvesNestedMembersOnceWithoutLeakingUnrelatedGroups() {
        val groups = listOf(
            group("project", listOf("one"), listOf("team", "missing")),
            group("team", listOf("one", "two"), listOf("project")),
            group("other", listOf("three"), emptyList())
        )
        assertEquals(setOf("one", "two"), groupAgentKeys("project", groups))
        assertEquals(emptySet<String>(), groupAgentKeys("missing", groups))
    }
}
