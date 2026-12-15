package studio.otherstuff.ambulando.core.management

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class VisibleAccessTest {
    private fun row(json: String) = AdministrationRow.parse(Json.parseToJsonElement(json).jsonObject)
    private val direct = row("""{"principal_type":"actor","principal_id":"brick","access_level":"view"}""")
    private val shared = row("""{"principal_type":"group","principal_id":"trusted","access_level":"contribute"}""")
    private val child = row("""{"id":"child","members":[{"actor_id":"brick"}]}""")
    private val parent = row("""{"id":"trusted","child_group_ids":["child"]}""")
    private val brick = AccessSubject("brick", false)
    @Test fun lateExactAndAliasesBeatPrefixAndPartial() {
        val rows = List(600) { "team Alex $it" } + listOf("Alexandra", "Alex", "Alias")
        assertEquals(listOf("Alex", "Alias", "Alexandra"), rows.rankedIdentities("alex") {
            if (it == "Alias") listOf(it, "ALEX") else listOf(it)
        }.take(3))
    }
    @Test fun removingDirectLeavesNestedPathAndDetachingLeavesDirect() {
        val groups = listOf(parent, child)
        val all = listOf(shared, direct)
        assertEquals(2, visiblePaths(brick, groups, all).size)
        assertEquals(GrantPath(shared, listOf("child", "trusted")), visiblePaths(brick, groups, listOf(shared)).single())
        val detach = MembershipChange("trusted", AccessSubject("child", true), true)
        assertEquals(direct, visiblePaths(brick, groups, all, detach).single().grant)
        assertTrue(visiblePaths(brick, listOf(parent), listOf(shared)).isEmpty())
    }
    @Test fun cyclesTerminateAndAlternateMembershipRemains() {
        val second = row("""{"id":"trusted","members":[{"actor_id":"brick"}],"child_group_ids":["child","trusted"]}""")
        val change = MembershipChange("child", brick, true)
        assertEquals(listOf("trusted"), visiblePaths(brick, listOf(child, second), listOf(shared), change).single().via)
        assertEquals(2, visiblePaths(brick, listOf(child, second), listOf(shared)).size)
    }
    @Test fun protectedOrUnknownGrantIsNeverConverted() {
        assertTrue(direct.editableGrant)
        for (level in listOf("custom", "manage", "future")) assertFalse(direct.copy(fields = direct.fields + ("access_level" to level)).editableGrant)
        assertFalse(row("""{"principal_type":"actor","principal_id":"a","access_level":"view","permissions":["channel.grants.manage"]}""").editableGrant)
    }
}
