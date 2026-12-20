package studio.otherstuff.ambulando.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.theme.NoticeTone
import studio.otherstuff.ambulando.core.routines.RoutineTriggerConsent
import studio.otherstuff.ambulando.core.agentconfig.AgentAuthority
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigProjection
import studio.otherstuff.ambulando.core.agentconfig.AgentEdition
import studio.otherstuff.ambulando.core.agentconfig.AgentEditionKind
import studio.otherstuff.ambulando.core.agentconfig.AgentFolder
import studio.otherstuff.ambulando.core.agentconfig.AgentFolderMode
import studio.otherstuff.ambulando.core.agentconfig.AgentGrant
import studio.otherstuff.ambulando.core.agentconfig.AgentHarness
import studio.otherstuff.ambulando.core.agentconfig.AgentInternet
import studio.otherstuff.ambulando.core.agentconfig.AgentMachine
import studio.otherstuff.ambulando.core.agentconfig.AgentSettings

class RemoteAgentFormTest {
    private val npub = "npub10elfcs4fr0l0r8af98jlmgdh9c8tcxjvz9qkw038js35mp4dma8qzvjptg"
    private val mini = AgentMachine("d942733d-a8b4-44d2-b18f-6a1ef8c1f4d9", "Mac mini", npub, false,
        listOf("claude_code/claude-opus-5-5", "pi", "opencode/anthropic/claude-haiku-5-5"), "2026-12-20T00:00:00Z")
    private val silent = AgentMachine("e942733d-a8b4-44d2-b18f-6a1ef8c1f4d9", "MacBook", npub, false, null, null)
    private val none = AgentMachine("c942733d-a8b4-44d2-b18f-6a1ef8c1f4d9", "Old Mac", npub, false, emptyList(), "2026-12-20T00:00:00Z")
    private val machines = listOf(mini, silent, none)
    private val ws = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val owner = "a942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"
    private val rick = "b942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"

    private val ready = RemoteAgentForm(name = "Researcher", machineId = mini.bindingId, modelId = "claude-opus-5-5")

    @Test fun completeCreateCanBeSaved() {
        assertNull(ready.problem(machines))
        assertEquals(AgentEdition.TEMPLATE_VERSION, ready.settings().templateVersion)
    }

    @Test fun modelsAreOnlyWhatTheMachineReportsForTheHarness() {
        assertEquals(listOf("claude-opus-5-5" to "claude-opus-5-5"), ready.models(machines))
        assertEquals(listOf("" to "default"), ready.copy(harness = AgentHarness.PI).models(machines))   // default-only CLI
        assertEquals(listOf("anthropic/claude-haiku-5-5" to "anthropic/claude-haiku-5-5"), ready.copy(harness = AgentHarness.OPENCODE).models(machines))
        assertEquals(emptyList<Pair<String, String>>(), ready.copy(harness = AgentHarness.CODEX).models(machines))
        // No silent fallback: an explicit model, or a default the harness doesn't report, can't be saved.
        assertEquals("Choose a model this machine reports.", ready.copy(harness = AgentHarness.PI).problem(machines))
        assertEquals("Choose a model this machine reports.", ready.copy(modelId = "").problem(machines))
        assertNull(ready.copy(harness = AgentHarness.PI, modelId = "").problem(machines))
    }

    @Test fun createNeedsNameMachineAndAReportedModel() {
        assertEquals("Name the agent.", ready.copy(name = " ").problem(machines))
        assertEquals("Choose a machine.", ready.copy(machineId = null).problem(machines))
        assertEquals("Choose a model this machine reports.", ready.copy(modelId = "claude-sonnet-5-5").problem(machines))
    }

    @Test fun machinesWithoutUsableModelsExplainWhy() {
        assertTrue(ready.copy(machineId = silent.bindingId, modelId = null).problem(machines)!!.contains("hasn't reported its models"))
        assertTrue(ready.copy(machineId = none.bindingId, modelId = null).problem(machines)!!.contains("no usable model"))
        assertTrue(ready.copy(machineId = silent.bindingId).models(machines).isEmpty())
        assertEquals("That machine is no longer enrolled.", ready.copy(machineId = mini.bindingId).problem(listOf(mini.copy(revoked = true))))
    }

    private fun edition(n: Int, by: String, s: AgentSettings, kind: AgentEditionKind = if (n == 1) AgentEditionKind.CREATE else AgentEditionKind.EDIT) =
        AgentEdition("00000000-0000-4000-8000-00000000000$n", owner, "f942733d-a8b4-44d2-b18f-6a1ef8c1f4d9", n, kind,
            if (n == 1) null else "00000000-0000-4000-8000-00000000000${n - 1}", ws, mini.bindingId, s, by, "2026-12-20T00:00:0${n}Z")

    private val base = AgentSettings("Researcher", AgentHarness.PI, "retired/model", listOf(npub), AgentInternet.WEEK, listOf(AgentFolder.of("/a", AgentFolderMode.READ_WRITE)), "1")
    private val delegates = AgentAuthority(owner, listOf(AgentGrant("00000000-0000-4000-8000-000000000200", rick, true, true, owner)), memberActorIds = setOf(owner, rick))
    private fun agent(vararg editions: AgentEdition) = AgentConfigProjection.project(editions.toList(), emptyList(), delegates).single()

    @Test fun editingLoadsTheRequestedSettingsAndKeepsAnUnchangedModel() {
        val a = agent(edition(1, owner, base))
        val form = RemoteAgentForm.of(a)
        assertEquals(AgentHarness.PI, form.harness)
        assertEquals(AgentInternet.WEEK, form.internet)
        assertEquals("1", form.templateVersion)
        assertNull(form.problem(machines, a))                       // not reported any more, but unchanged
        assertEquals("Choose a model this machine reports.", form.copy(modelId = "other").problem(machines, a))
        // Narrowing as a Chief of Staff is fine; keeping existing access is not widening.
        assertNull(form.copy(internet = AgentInternet.OFF, folders = emptyList()).problem(machines, a, delegate = true))
        assertNull(form.problem(machines, a, delegate = true))
    }

    @Test fun aChiefOfStaffCannotWidenBeyondTheOwnersBaseline() {
        val a = agent(edition(1, owner, base))
        val form = RemoteAgentForm.of(a)
        val wider = "Only the workspace owner can add folders, internet access or instructors."
        assertEquals(wider, form.copy(internet = AgentInternet.ALWAYS).problem(machines, a, delegate = true))
        assertEquals(wider, form.copy(instructors = listOf(npub, "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5")).problem(machines, a, delegate = true))
        assertEquals(wider, form.copy(folders = form.folders + AgentFolder.of("/b", AgentFolderMode.READ_ONLY)).problem(machines, a, delegate = true))
        assertNull(form.copy(internet = AgentInternet.ALWAYS).problem(machines, a))      // the owner may
        // A delegate's own unapplied narrowing becomes the head, but the baseline stays the owner's revision.
        val narrowed = agent(edition(1, owner, base), edition(2, rick, base.copy(internet = AgentInternet.OFF)))
        assertEquals("00000000-0000-4000-8000-000000000001", narrowed.chain.baseline!!.id)
        assertNull(RemoteAgentForm.of(narrowed).copy(internet = AgentInternet.WEEK).problem(machines, narrowed, delegate = true))
        // And the owner editor sees what their save would approve relative to that baseline.
        assertEquals(listOf("internet"), base.copy(internet = AgentInternet.ALWAYS).widens(narrowed.chain.baseline!!.settings))
    }

    @Test fun semanticCopyKeepsPortableSettingsButNeedsANewMachineAndModel() {
        val copy = RemoteAgentForm.copyOf(agent(edition(1, owner, base)))
        assertEquals("Copy of Researcher", copy.name)
        assertNull(copy.machineId)
        assertNull(copy.modelId)
        assertEquals(listOf(AgentFolder.of("/a", AgentFolderMode.READ_WRITE)), copy.folders)
        assertEquals("Choose a machine.", copy.problem(machines))
    }

    @Test fun availabilityNotesArePlain() {
        assertNull(availabilityNote("ready"))
        assertTrue(availabilityNote("needs_schema_update")!!.contains("schema update"))
        assertTrue(availabilityNote("encrypted_workspace")!!.contains("standard"))
    }

    @Test fun assignmentStandsAndTheNoticeShowsWhetherConsentWasApplied() {
        val ok = RoutineTriggerConsent.Outcome.Signed
        assertEquals(NoticeTone.SUCCESS, assignmentNotice(3, true, ok).first)
        assertTrue(assignmentNotice(3, true, ok).second.contains("without enabling it there"))
        assertEquals(NoticeTone.SUCCESS, assignmentNotice(3, true, RoutineTriggerConsent.Outcome.AlreadySigned).first)
        // Storage 6: the local enable is the normal path, not a failure.
        val v6 = assignmentNotice(3, true, RoutineTriggerConsent.Outcome.NotApplied("needs_schema_update"))
        assertEquals(NoticeTone.SUCCESS, v6.first)
        assertTrue(v6.second.startsWith("Version 3 assigned.") && v6.second.contains("Enable Agent Host schedule"))
        // A real failure is never suppressed: the assignment stands, consent isn't claimed and the reason is shown.
        for (code in listOf("self_authorisation", "not_authorised", "http_503")) {
            val (tone, text) = assignmentNotice(3, true, RoutineTriggerConsent.Outcome.NotApplied(code))
            assertEquals(code, NoticeTone.WARNING, tone)
            assertTrue(text, text.startsWith("Version 3 assigned.") && text.contains("Enable Agent Host schedule") && !text.contains("without enabling it there"))
        }
        assertTrue(assignmentNotice(3, true, RoutineTriggerConsent.Outcome.NotApplied("http_503")).second.contains("http_503"))
        assertEquals(NoticeTone.SUCCESS to "Version 3 assigned to its Routine device.", assignmentNotice(3, false, null))
    }
}
