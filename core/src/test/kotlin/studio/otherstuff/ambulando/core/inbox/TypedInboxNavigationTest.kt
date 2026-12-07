package studio.otherstuff.ambulando.core.inbox

import org.junit.Assert.*
import org.junit.Test

class TypedInboxNavigationTest {
    private data class S(val id: String, val name: String)
    private data class C(val id: String, val scope: String, val inbox: Boolean)
    private val ws = "00000000-0000-4000-8000-000000000001"
    private val app = studio.otherstuff.ambulando.core.sample.SampleIds.APP
    private fun hide(scopes: List<S>, channels: List<C>) = PersonalInboxProtocol.withoutInboxContainers(ws, app, scopes, channels, { it.id }, { it.scope }, { it.inbox }, { it.name == "Inbox" })

    @Test fun theTypedInboxChannelAndAScopeHoldingOnlyInboxChannelsAreNotOrdinaryNavigation() {
        val (scopes, channels) = hide(listOf(S("s1", "Home"), S("s2", "Inbox")), listOf(C("c1", "s1", false), C("c2", "s2", true)))
        assertEquals(listOf("s1"), scopes.map { it.id }); assertEquals(listOf("c1"), channels.map { it.id })
    }

    @Test fun aScopeNamedInboxThatHoldsARealChannelStaysAndOnlyTheInboxChannelIsHidden() {
        val (scopes, channels) = hide(listOf(S("s2", "Inbox")), listOf(C("c2", "s2", true), C("c3", "s2", false)))
        assertEquals(listOf("s2"), scopes.map { it.id }); assertEquals(listOf("c3"), channels.map { it.id })
    }

    @Test fun anInboxChannelOfAnotherScopeNameIsStillHidden() {
        val (scopes, channels) = hide(listOf(S("s1", "Work")), listOf(C("c1", "s1", true), C("c2", "s1", false)))
        assertEquals(listOf("s1"), scopes.map { it.id }); assertEquals(listOf("c2"), channels.map { it.id })
    }
}
