package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonNull
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.management.GroupDirectory
import studio.otherstuff.ambulando.core.transport.*

class AgentEnrollmentRecoveryTest {
    @Test fun membershipRequiresActualSystemLinksAndAnAgentIdentity() {
        val agent = CoreAuthorityMember("actor", "key", "agent", "member")
        val groups = listOf(CoreAuthorityGroup("a","Agents","system"), CoreAuthorityGroup("w","Workspace","system"))
        val state = CoreAuthoritySnapshot("workspace", "1", listOf(agent), groups, groups.map { CoreAuthorityGroupMember(it.groupId, agent.actorId) })
        assertTrue(state.hasAgentGroups(agent))
        for (link in state.groupMembers) assertFalse(state.copy(groupMembers = listOf(link)).hasAgentGroups(agent))
        assertFalse(state.copy(groups = groups.map { it.copy(kind = "custom") }).hasAgentGroups(agent))
        val legacy = agent.copy(kind = "human", role = "agent")
        assertTrue(state.copy(members = listOf(legacy)).hasAgentGroups(legacy))
        val human = legacy.copy(role = "member")
        assertFalse(state.copy(members = listOf(human)).hasAgentGroups(human))
        for (name in listOf("Agents", "Workspace", "Admins", "People")) {
            assertNotNull(GroupDirectory.automaticMembership("system", name, true))
            assertNull(GroupDirectory.automaticMembership("system", name, false))
            assertNull(GroupDirectory.automaticMembership("custom", name, true))
        }
    }

    @Test fun onlyBooleanTrueConfirmsManagedMembershipOnAnUnencryptedServer() {
        fun label(flag: Any) = GroupDirectory.automaticMembership(
            studio.otherstuff.ambulando.core.management.AdministrationRow.parse(
                jsonObjectOf("kind" to "system", "name" to "Agents", "membership_managed" to flag)), false)
        assertNotNull(label(true))
        assertNull(label(false))
        assertNull(label("true"))
        assertNull(label(JsonNull))
    }

    @Test fun subscriptionRequiresCurrentPositiveEvidence() {
        val config = jsonObjectOf("enabled" to true)
        val status = jsonObjectOf("enabled" to true, "running" to true, "error" to JsonNull)
        status.requireRunningSubscription(config)
        for (item in listOf(
            jsonObjectOf("enabled" to true, "running" to true),
            jsonObjectOf("enabled" to false, "running" to true, "error" to JsonNull),
            jsonObjectOf("enabled" to true, "running" to false, "error" to JsonNull),
            jsonObjectOf("enabled" to true, "running" to true, "error" to "failed"),
        )) assertThrows(TowerError.Http::class.java) { item.requireRunningSubscription(config) }
        assertThrows(TowerError.Http::class.java) { status.requireRunningSubscription(jsonObjectOf("enabled" to false)) }
    }
}
