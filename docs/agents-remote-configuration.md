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
- **Device checks.** `RemoteAgentsDeviceTest` drives the real section, editor and Chief of Staff dialog on an emulator
  over the real store and sync. `RemoteAgentsAppDeviceTest` opens the full app with the profile bundled.

## Starting out and privacy

The agent tables are owner-private (`owner_or_grant`). There is no channel, DM or container rule, so settings are
never exposed to other channel readers. The same scope applies on every client.

- **The owner starts alone.** With no grants, offers or delegates, the owner creates on any enrolled binding from
  their device directory. They can then add the first delegate with an `agent_grants` row for a workspace member.
- **A Chief of Staff uses a binding the owner already offers.** A delegate never sees the device directory. They can
  draft only on an enrolled binding the owner offered in `agent_machines`. Without a grant they see nothing.

## Authority (checked again before every send or retry)

Delegates are `ownerDelegates`: live `agent_grants` rows the owner created with `can_read` and `can_write`, for
current workspace members only. If the member list has not been read yet, nobody is a delegate (fail closed).
Instructors, roles and channel grants confer nothing.

A delegate's device can't read other grants, so it doesn't judge a peer delegate's edits itself. It trusts the path to
the requested edition the owner session reported in its status (as well as the applied path), and leaves later edits by
authors it can't place unjudged (`ignored`, never `rejected`). Its own next save steps from that head. NStack and the
Mac enforce the full rule; widening is still measured only against applied or owner-written revisions.

`AgentWriteRules` checks:

- **Signer.** The signer must be the owner or a delegate (`not_authorised`), and the row must be in the owner's scope.
- **Owner-only kinds.** Adopt is only for the owner session on the machine. Promote needs the owner. Both are
  refused otherwise with `owner_only`.
- **Stepping from the head.** Every save steps from the head of the valid path: base = head and revision = head + 1.
  Otherwise it is refused with `conflict`. A conflicted save stays on the device with its settings. Editing it again
  rebases it on the new head.
- **Binding and home.** Edits keep the root's binding and home (`binding_changed`).
- **Machines.** The owner chooses from the device directory; a delegate only from the owner's offers
  (`binding_not_offered`). Revoked machines are refused.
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
stage it, because the owner activates it from the Mac app once every machine reports its models.
`AgentsStorage7CapabilitiesTest` drives every gate with capabilities captured from a real Tower on storage 6 and 7.
