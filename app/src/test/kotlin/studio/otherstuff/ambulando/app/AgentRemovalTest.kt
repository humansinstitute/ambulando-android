package studio.otherstuff.ambulando.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.CoreAuthorityMember
import studio.otherstuff.ambulando.core.appdata.CoreAuthoritySnapshot

class AgentRemovalTest {
    private val roster = CoreAuthoritySnapshot("w", "1", listOf(
        CoreAuthorityMember("1", "owner", "human", "owner"),
        CoreAuthorityMember("2", "admin", "human", "admin"),
        CoreAuthorityMember("3", "offline", "agent", "agent"),
        CoreAuthorityMember("4", "service", "service", "member"),
        CoreAuthorityMember("5", "protected", "agent", "admin"),
        CoreAuthorityMember("6", "legacy", "agent", "member"),
    ), emptyList(), emptyList())

    @Test fun onlyOrdinaryAgentMembershipsAreEligible() {
        listOf("owner", "admin").forEach {
            assertEquals(listOf("offline", "legacy"), removableAgents(roster, it))
        }
    }

    @Test fun requireKnownAdministrator() {
        listOf("missing", "legacy").forEach {
            assertTrue(runCatching { removableAgents(roster, it) }.isFailure)
        }
    }
}
