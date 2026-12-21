# Remote agent configuration (Android)

Android creates and edits Ambulando agents on an enrolled Mac through App Data storage 7 (contract draft 5, the
reference rules in sol `src/app-data/agents-contract.js`). The tables are `agent_grants`, `agent_machines`,
`agent_editions`, `agent_status` and `routine_trigger_consents`. All five are private to the workspace owner and the
grantees the owner names (`owner_or_grant`). There are no channel containers, so channel readers learn nothing.

The build bundles the storage 7 release fixture verbatim from sol (`app-schema/ambulando-agents-v7.json`, version 7,
sha `2ab2003e…`). `AgentConfigProfile.bundled` uses it only when four checks pass:

- the manifest's own canonical digest equals the reviewed pin;
- it installs over the bundled Routines storage 6;
- it declares every agent table;
- the pin was set by a release review, never taken from a server reply.

Android never stages or approves storage 7; the owner does that on the Mac. Until a workspace runs storage 7, the owner
sees why the section is unavailable, members see nothing, and an assignment keeps its local enable.

## What is portable

Only these settings travel: name, harness, model ID, instructors, internet mode, folders and the template reference.
Purpose, personality, `AGENTS.md`, memory, files, keys, credentials, skills and harness versions stay on the machine.
The Mac owner session adopts existing agents through those portable settings only. It makes no new identity and syncs
no files.

## Wire

- **Editions** are immutable rows `{id, owner_id, agent_id, payload}`. The wire has no nulls: `base_edition_id ""`,
  `applied_edition_id ""`, `applied_revision_no 0` and `agent_npub ""` mean "none".
- **Nothing is unique, so nothing can be reserved.** An edition's revision must be its base's revision + 1 (1 without a
  base). Any other number is ignored, including `2147483647`.
- **Chain walk.** `AgentConfigProjection.requestedEdition` starts with no base. At each step it takes the best eligible
  child, in this order:
  1. the applied path, from the owner-written status;
  2. a root over a backup;
  3. the owner over a delegate;
  4. the earliest server time, then id.
- **Eligibility.** A child is eligible only when it is on the applied path or its author is authorised now. Adopt and
  promote require the owner.
- **Consumer checks** (`settingsProblem`). Rows the parser refuses are dropped before selection: bad names, model IDs,
  instructors (lowercase npubs with a valid checksum, distinct) or folders (canonical paths, distinct).
- **What the screen surfaces.**
  - Children whose author is not authorised now are `rejected`.
  - Authorised siblings that lost are `conflicts` (shown as superseded, with a notice in the editor; never applied or
    retried).
  - Everything else is `ignored`.
  - All three are counted on the agent's row.
- **Revocation never rolls back.** An applied revision keeps its place. Unapplied edits by the revoked person are
  rejected, and the owner continues from the applied revision.
- **Status and offers.** Only owner-written rows in the owner's scope count: `currentStatus` and `offeredBindings`.
- **Model IDs are harness-qualified.** `<harness>/<model>` is an explicit model. Bare `<harness>` is a default-only
  CLI, saved as `model_id ""`. They come only from the machine's own report. There is no catalogue and no
  substitution.
- **Shared vectors.** `core/src/test/resources/agents/shared-vectors.json` is a verbatim copy of sol
  `tests/fixtures/agents-channel/vectors.json` (selection draft 3). `AgentSharedVectorsTest` consumes `selection`,
  `status_selection`, `access_rules`, `expands_access` and `model_usable`; `AgentConfigTest` consumes `consent_event`.
  `agent-edition-v1.json` is the Android edition vector.
- **Device checks.** `RemoteAgentsDeviceTest` drives the real section and editor on an emulator
  over the real store and sync. `RemoteAgentsAppDeviceTest` opens the full app with the profile bundled.

## Starting out and privacy

The agent tables are owner-private (`owner_or_grant`). There is no channel, DM or container rule, so settings are
never exposed to other channel readers. The same scope applies on every client.

- **The owner starts alone.** With no grants, offers or delegates, the owner creates on any enrolled binding from
  their device directory. Manage the existing workspace Chief of Staff assignment in Settings.
- **A Chief of Staff uses a binding the owner already offers.** A delegate never sees the device directory. They can
  draft only on a binding offered in `agent_machines` through **Let delegates draft agents on this Mac**. Setup still needs owner approval.

## Authority (checked again before every send or retry)

Android checks the workspace Chief of Staff assignment, its ACL, owner, application, actor and current agent membership.
A missing, older or conflicting assignment gives no editing rights. Neither old `agent_grants` rows nor readable data
establish authority. NStack still enforces row access independently. Routine consent uses its own check.

An applied revision stays in the chain after reassignment. A pending request in machine status cannot restore
the former editor’s authority. Widening is measured against applied or owner-written revisions.
`AgentWriteRules` checks:

- **Signer.** The signer must be the owner or a delegate (`not_authorised`), and the row must be in the owner's scope.
- **Owner-only kinds.** Adopt is only for the owner session on the machine. Promote needs the owner. Both are
  refused otherwise with `owner_only`.
- **Stepping from the head.** Every save steps from the head of the valid path: base = head and revision = head + 1.
  Otherwise it is refused with `conflict`. A conflicted save stays on the device with its settings. Editing it again
  rebases it on the new head.
- **Binding and home.** Edits keep the root's binding and home (`binding_changed`).
- **Machines.** The owner chooses from the device directory; a Chief of Staff drafts new agents only on offered machines
  (`binding_not_offered`). Existing edits keep their binding and need no drafting offer.
- **Models.** A changed model must be one the machine reports (`model_unavailable`).
- **Widening.** A delegate's edit may not widen folders (a new exact path, or `read_only` → `read_write`), internet or
  instructors beyond the `baseline`: the last revision on the path that was applied or written by the owner
  (`owner_approval_required`).
- **Owner saves.** An owner editing on top of a delegate's pending change is shown what their save would approve.

A later edit made while an earlier save was on the wire replaces it locally. If the earlier save lands after all
(committed, or a retry NStack had already applied), the later edit is rebased to the next revision on top of it; a
late outcome never re-adds or overwrites the later edit.

Some refusals reject the queued save, which is kept until the person edits or discards it: authority, conflicts,
widening, adopt and promote. Missing machines or models hold the save until restored. The machine's owner session
applies the same rules and asks its local owner before provisioning.

## Backup and promotion

The owner or a delegate can store a passive backup in another open workspace where they hold that role. The first
backup is revision 1; each refresh is the next revision, based on the previous backup. A backup is never applied.
Only the target workspace's owner can promote it, choosing a machine in that workspace. The promotion is the next
revision based on the latest backup, and the machine previews and approves it.

## Routine trigger consent

After a scheduled Routine edition is assigned on Android, `RoutineTriggerConsent` signs a kind 33358 event for exactly
that assignment: workspace, app, record, owner, channel, routine, version, decision, binding and digest. The requester
signs it. That is the workspace owner, or a current member with the owner's live read-and-write delegation for agent
settings, who did not write that edition (`self_authorisation` otherwise). Requester, owner and membership come from
verified local state, the last agent settings sync. The row is in the owner's scope, and NStack records the requester as
its author. Before anything is signed, Android reuses an equal consent by the same requester. Readers keep one consent per
owner, author and pins: the earliest by `created_at`, then `id` (shared `consent_dedup` vectors).

The assignment stands whatever happens to the consent, and the notice says what actually happened:
- consent signed or already present;
- the workspace is still on storage 6, so the Mac needs its local enable;
- consent was refused or failed, so the reason is shown and the Mac still needs its local enable.

The assigned Mac may then run that assignment's approved triggers without a local enable, after checking every rule again
with the full grant list. Consent is never an approval, an assignment or a proxy. Edition review and every execution check
stay as they are. Routines v6 keeps working.

## Storage 7 and the existing data

Agents storage 7 (`2ab2003e…`) extends Routines v6 and keeps every earlier table unchanged. Each existing gate admits it
at that exact digest, taken from the bundled release that is verified on load:
- the legacy Inbox (read profile 2, `InboxProfiles`);
- the Typed Inbox (read profile 3, through the Chief of Staff successors);
- the Chief of Staff (read profile 5, `TypedChiefOfStaffPackage.bundled`);
- Routines (read profile 6).

Any other version 7 digest is unsupported everywhere. NStack Schema shows storage 7 once it is applied but never offers to
stage it, because the owner activates it from the Mac app.
`AgentsStorage7CapabilitiesTest` drives every gate with capabilities captured from a real Tower on storage 6 and 7.

## Workspace owner review

Storage 9 adds the immutable `agent_remote_events` chain to storage 8. Android checks the exact manifest digest
and verified read profile. Install only after NStack enforces the remote approval contract and older writers are
drained. In a standard workspace, the owner opens Settings → Manage Workspace → NStack Schema.
At version 7, review version 8 first. At version 8, review version 9 separately. Deferring leaves the
installed schema unchanged. Android checks the bundled release against the exact version 8 base,
verifies the staged inventory and checksum, then checks the installed version and active bindings.
If confirmation was interrupted, reopen Settings and refresh before retrying. A matching existing stage
can be approved without restaging. Other staged contents block approval. No device vote is needed.
Installation grants no runtime permission. Decisions are event inserts and never create legacy editions.

In Agents, the owner can inspect the full proposed specification and event ID, approve, reject, or request changes.
The proposal carries initial instructions and working folder separately from portable settings. No host files or
credentials are copied. Changes require a new complete proposal and a new review. The owner may revoke approval
until the target claims it. A claim records owner authority, not proof of machine identity. The target must check
local opt-in and filesystem policy and reconcile its local identity before reporting a result.

The workspace's agent sync job reads all visible pages and follows predecessor IDs. A decision is queued in the
boundary's SQLite snapshot with its exact predecessor, revision, event and mutation IDs. It stays queued offline.
On refresh, a previously committed ID resolves a lost acknowledgement. Invalidated decisions require fresh review
and are never silently rebased. A failed host result requires local reconciliation before further provisioning.
