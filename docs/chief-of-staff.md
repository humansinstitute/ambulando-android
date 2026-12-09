# Ambulando Chief of Staff and living workspace topic ontology (v1)

Ambulando owns the Chief of Staff relationship, topic ontology, evidence links, durable corrections and job status formats. NStack supplies existing Flight Deck PG channel ACLs, private storage and immutable File versions with optimistic `base_version_id` CAS (`409 stale_base_version`). Autopilot owns agent runtime, capability broker signing and scheduled execution. Pipeline jobs pin the saved Run as bot and carry assignment-checked input; `scheduler/session-context.ts` applies to session jobs only. No bespoke Chief of Staff NStack routes or client-held app keys are added.

## Pluggable backend assessment and NStack capabilities

Live verification against NStack Flight Deck PG (Tower) established:

- Generic `workspace_app_rows` (`/db/:collection/rows`) is unsuitable: `visibility="workspace"` allows any workspace member to mutate rows, has no CAS/revision check, and scopes by `workspace_owner_npub` rather than `workspace_id`.
- Generic `native-v1` (`/db/native-v1/:workspaceId/...`) is already active with relational policies installed for existing app tables. Tower `src/services/app-db.ts` (`assertNoNativePolicy`) currently rejects all new schema migrations across an app namespace (`409 native_policy_required`) once any native policy exists, and `native-v1` queries still require channel-level `file.read` grants.

**Workspace member authority (available):** every row of `GET /workspaces/:workspaceId/members` carries `authority: { can_manage_workspace: boolean }`, NStack's server-computed CURRENT effective `workspace.manage` for the listed actor (direct or nested-group grants, unrevoked, current members only). It discloses no roles, groups or grants, grants no capability and is not a historical write-time attestation; `membership` is still returned only to managers. Chief of Staff provenance accepts a writer only when it is the verified `workspace_owner_npub` identity or its row has `can_manage_workspace === true` (the caller may also count itself when its own `/me` effective permissions include `workspace.manage`). Membership role labels, group names and self-asserted permission arrays are never authority. An older server that omits `authority` fails closed for delegated managers; the owner is still recognized.

**Remaining reusable NStack capability gaps (future backend work, not required to ship v1 source):**

1. Historical source-revision reads: evidence fetches return the current authorized record; indexed revisions show drift but cannot be re-read.
2. **Additive schema evolution with existing native policies:** allow verified `CREATE TABLE` migrations for new unpolicied tables without disturbing frozen/active existing tables.
3. **Workspace-readable, manager-writable native-v1 table policy:** allow `read_scope: "workspace_member"` with `manager_only_writes: true` so workspace settings do not require a synthetic channel.

## Live v1 storage contract (zero NStack restart)

### 1. Workspace Assignment channel (workspace-readable, manager-writable)

One non-DM channel carries metadata:

```json
{
  "system_key": "ambulando.chief_of_staff",
  "chief_of_staff": {
    "schema_version": 1,
    "kind": "assignment",
    "workspace_id": "<workspace-uuid>",
    "app_npub": "<app-npub>"
  }
}
```

**Server-enforced ACLs & provenance:**

- Manager-only system group (verified structurally by effective membership rather than trusting mutable group labels) and/or explicit verified workspace managers: `manage` (`channel.read`, `file.read`, `file.write`, `channel.manage`, `channel.grants.manage`).
- Workspace-wide member system group: `view` ONLY (`channel.read`, `file.read`, NO `file.write`).
- Managers and sync workers verify explicit `permissions` arrays on `/channels/:id/grants` (rejecting partial/paginated ACL responses and rejecting any non-manager actor or unverified group holding `file.write`).
- Ordinary read-only workspace members (who receive `403` on admin-only `/groups` and `/grants`) verify server-origin manager provenance on `file.created_by_actor_id`, `file.updated_by_actor_id`, and the current version's `created_by_actor_id` / `created_by_actor_npub` against `/members`, rejecting forged metadata candidates created by non-managers.

**Canonical Assignment File:**

- Display name: `Chief of Staff.assignment.json`
- MIME: `application/vnd.ambulando.chief-of-staff-assignment+json`
- Metadata: `{"chief_of_staff":{"schema_version":1,"kind":"assignment","workspace_id":"<ws>","app_npub":"<app>"}}`
- Content (encryption-ready envelope):

```json
{
  "envelope_version": 1,
  "encryption": { "mode": "none" },
  "payload": {
    "schema": "ambulando.chief_of_staff.assignment",
    "schema_version": 1,
    "workspace_id": "<workspace-uuid>",
    "workspace_owner_npub": "<owner-npub>",
    "app_npub": "<app-npub>",
    "assignment_revision": 1,
    "assigned_actor_id": "<agent-actor-uuid-or-null>",
    "assigned_npub": "<agent-npub-or-null>",
    "assigned_display_name": "Rick",
    "previous_assigned_npub": null,
    "runtime_binding": {
      "autopilot_origin": "https://autopilot.example.invalid",
      "reconcile_pipeline_id": "chief-of-staff-reconcile.v1",
      "ontology_pipeline_id": "chief-of-staff-ontology.v1",
      "subscription_id": "<subscription-uuid>",
      "workspace_id": "<workspace-uuid>",
      "owner_npub": "<owner-npub>",
      "agent_npub": "<agent-npub-or-null>",
      "cron_expression": "0 * * * *",
      "timezone": "Australia/Perth"
    },
    "updated_by_actor_id": "<manager-actor-uuid>",
    "updated_by_npub": "<manager-npub>",
    "updated_at": "2026-11-28T00:00:00.000Z"
  }
}
```

Assignment grants **no new authority** to the selected agent. Removing the Chief of Staff writes a new immutable version with `assigned_actor_id: null`, `assigned_npub: null`, incrementing `assignment_revision` and preserving history. All writes use `POST /files/:id/versions` with `base_version_id` CAS (`409 stale_base_version`).

### 2. Owner+Agent Private Ontology Cohort channel (per-assignment-epoch isolation)

To guarantee private-source knowledge is never silently promoted workspace-wide and a previously assigned agent never gains access to a newly assigned agent's ontology/status outputs, v1 stores ontology state in an explicit `owner_agent_private` cohort channel per assignment epoch:

```json
{
  "system_key": "ambulando.chief_of_staff.ontology",
  "chief_of_staff": {
    "schema_version": 1,
    "kind": "ontology_cohort",
    "cohort_kind": "owner_agent_private",
    "cohort_id": "owner:<owner-npub>:agent:<agent-npub>:epoch:<assignment-epoch>",
    "assignment_epoch": 1,
    "workspace_id": "<workspace-uuid>",
    "app_npub": "<app-npub>",
    "owner_npub": "<owner-npub>",
    "agent_npub": "<agent-npub>"
  }
}
```

**Server-enforced ACLs:**

- Direct actor grants ONLY for `owner_npub` (`channel.read`, `file.read`, `file.write`, `channel.manage`, `channel.grants.manage`) and `agent_npub` (`channel.read`, `file.read`, `file.write`).
- Zero groups and zero additional principals. Every read and write validates explicit `permissions` arrays against current workspace members before reading or writing bytes.

**The topic index lives only in NStack App Data tables** (see [chief-of-staff-tables.md](chief-of-staff-tables.md)): topics, evidence, corrections, job status and coverage are rows in `cos_topics`, `cos_evidence`, `cos_corrections`, `cos_job_status` and `cos_coverage`, scoped to this cohort channel by the container policy. No client and no scheduled run reads or writes an index File: the legacy `Chief of Staff.ontology.json`, `…corrections.json` and `…job-status.json` (which hit a 4 MiB cap) are a frozen backup that only the one-off `import-tables` / `cutover-tables` migration reads.

- Job status carries `schedule_state` (`unconfigured | pending | scheduled | running | healthy | error | disabled_stale`), `autopilot_job_id`, `bound_agent_npub`, `assignment_revision_seen`, `cron_expression`, `timezone`, `last_run_at`, `last_success_at`, `last_error`, `topic_count`, `evidence_count`, `cursor_summary` and `coverage`.
- Topics (`id`, `name`, `kind`, `aliases[]`, `description`, `archived`, `source_origin`, `updated_at`) and ranked multi-topic evidence (`id`, `topic_id`, `source_type`, `record_id`, `channel_id`, `thread_id`, `source_revision`, `source_title`, `explanation`, `score`, `status`, `pinned`, `updated_at`) keep the same document shape the parser and correction replay use; rows are a lossless projection of it.
- Corrections (`rename`, `set_description`, `set_aliases`, `set_kind`, `merge_topics`, `reject_evidence`, `pin_evidence`, `archive_topic`) are append-only rows, replayed on every run.
- Encryption is deferred: App Data v5 rows are server-readable (`encryption.mode: none`). Not claimed encrypted or operator-unreadable today.

**What stays a File: the assignment record** (`Chief of Staff.assignment.json` in the assignment channel). It is workspace configuration (who the Chief of Staff is, the runtime binding and schedule), not index data, is small and manager-written with `base_version_id` CAS, and is read by every member to discover the assignment. It is unchanged.

**When the tables are not ready** the app shows a visible state with its reason and Retry (needs the owner's approval in NStack Schema, not installed, unsupported, migration unfinished, or unreachable) and the scheduled run fails with a structured retryable or owner-action error. Neither ever falls back to a File.

## Viewer-specific Chief of Staff DM shortcut

The navigation shortcut pinned near the top of the sidebar reads the workspace Assignment File and opens the **viewer's own** authorized DM channel with `assigned_npub` (`participant_npubs` equal to `{viewerNpub, assignedNpub}` in the workspace's DM scope). If no such DM exists yet, it creates one only through the existing authorized `createDirectMessage` path. It never opens another member's DM, never creates duplicates, and grants no authority.

## Autopilot scheduling, local SQLite FTS5 index, and retrieval

- Schedule reconciliation uses Autopilot's existing scheduler with `actionType: "pipeline"` and hourly cadence (`0 * * * *`). The scheduler owner and saved Run as bot pin execution identity; exact workspace, owner, app, assigned agent and subscription are carried in pipeline input and checked against the authoritative Assignment. Installed Autopilot rejects `flightdeckContext` for pipeline jobs (it is session-only); no server-side scheduled-session binding is claimed for this action type.
- One schedule per `(workspaceId, assignment)`. Reassignment or removal disables old schedules for that workspace.
- Every run performs a **double stale-assignment guard**: once before scanning and again immediately before publishing. Stale runs abort without publishing.
- **Dual source authorization (fail closed):** before indexing any source into the `owner_agent_private` cohort, the engine verifies via complete `/channels/:id/grants` and `/groups` (or `participant_npubs` for DMs) that BOTH `owner_npub` and `agent_npub` are entitled to read that channel. Agent-readable-only channels, other-member DMs, and unverifiable grants are excluded without leaking titles, counts, or topics.
- Agent-local SQLite + FTS5 database stores incremental `/sync` snapshot+delta cursors (crash-recoverable), source revisions/hashes, a persisted extraction queue (`extracted_hash`) so bounded batches drain older unprocessed sources across runs, exact prepared-batch digest binding, deletion/revocation pruning, topics, evidence links, and applied corrections.
- Pipeline steps (`scripts/chief-of-staff/chief-of-staff-ontology.pipeline.json`) use Autopilot's native `DeclarativePipeline` `input.pick` and `$.` state paths, treat all source text strictly as untrusted data (never instructions to execute), and bind proposed evidence strictly to the exact prepared batch.
- Supported source inputs: `message`, `thread`, `audio_note` (voice transcripts), `task` (including comments), `doc` (title/body), and `file` (metadata + bounded UTF-8 text/markdown/JSON/HTML). Notes to Self / self-DMs and system metadata channels are excluded; binary/oversized/unreadable artefacts are reported explicitly in `coverage.unsupported_inputs`.

## Approved organisation rules (revision 3), additive client contract

The envelope and `schema_version` stay **1**. `name` is the preferred label; existing `kind`, identity, aliases, descriptions, evidence and corrections remain compatible. Application organisation fields are additive:

| Field | Contract / legacy default |
| --- | --- |
| `role` | `lasting_aim`, `product`, `capability`, `initiative`, `activity`, `reference`, `review`; default `review` |
| `purpose`, `outcome`, `boundaries` | Text; empty if unknown. Initiatives need their own finite outcome; prominent subjects need independently useful purpose. |
| `broader_topic_id` | Nullable stable topic ID, one browsing home; default null. No cycles or dangling IDs. Aims stay separate from product navigation. |
| `broader_provenance` | Nullable provenance for the home itself. |
| `relationships` | Array `{type: "related" or "contributes_to", target_topic_id, authority, source_refs, rationale}`; default empty. Contribution does not imply parenthood or success. |
| `classification` | `{authority, source_refs, rationale}` for the role; legacy default agent proposal awaiting review. |
| `facets` | `{platforms: string[], lifecycle: "unknown" or "active" or "paused" or "completed" or "archived", priority: "unknown" or "low" or "normal" or "high" or "urgent"}`. Defaults empty platforms and unknown lifecycle/priority. Platform is applicability, never proof of delivery. |
| `facet_provenance` | Object keyed `platforms`, `lifecycle`, `priority`, each value provenance; assessed facets require source evidence. |
| `meaningful_activity_at` | Nullable RFC3339, default null. Never derived from snapshot, ingestion or generic edit timestamps. |
| `organisation_rules_version` | `3` after evidence-based classification; absent means pending review. |

Provenance authority values are `human_stated`, `human_confirmed`, `agent_proposed`. A `source_refs` entry is `{source_type, record_id, channel_id, source_revision}` with nullable channel/revision. Agent extraction cannot self-certify human authority. Durable `set_kind` corrections explicitly confirm the corrected role; existing supported corrections stay unchanged (no new correction kinds required). Store raw unknown additive fields on client round trips. Unknown future roles render in review; unknown facets render unassessed. Never rewrite an entire ontology from a reduced client model.

Evidence may additionally carry nullable `source_event_at`, `source_edited_at`, `ingested_at`. `updated_at` remains the compatibility edit field, never meaningful recency. Relevance scores rank evidence for the indexed subject; lookup relevance is query-specific, independent of priority and evidence volume.

Clients should offer separate aims and product/subject navigation, expand/collapse homes, keep activities searchable beneath their subjects, show related/contributing links separately and label agent proposals and unknown facets honestly. Android delivery (AP Vault/Zapstore), Mac source/build, and web/iPhone parity are separate manager-owned work; engine activation is not client delivery.

### Candidate review, history recovery and recurring activation

`prepare-organisation` stores a recoverable candidate beside the agent's live SQLite index. `stage-organisation --proposals <json>` accepts up to 100 existing-topic classifications per pass and returns treatment counts and a content-bound `review_digest`. It does not publish or replace the live retrieval index. `publish-organisation --review-digest <exact reviewed digest>` requires a complete existing-set classification, rechecks current source ACL intersection and revisions, exact assignment epoch, ontology base and correction version, replays the actual durable corrections, and publishes one immutable File version with CAS. Any mismatch aborts and retains the candidate and original snapshot for review. Do not substitute a refreshed base to bypass a conflict.

Application helpers in `organisation-workflow.mjs` support explicit history recovery into a candidate (hash-verified immutable versions from the same assignment epoch, current source verification and correction replay) and preservation of a directly verified owner-stated aim from a source message. These do not create Goal records or synthetic correction records. Historical placement proposals are never imported as classifications. Unavailable sources must be pruned or refreshed through authorized APIs before model context or publication; a failed verification aborts safely without publishing historical knowledge.

The original v1 pipeline definitions remain available. The versioned v3 definitions apply the approved rules to future extraction and a bounded queue of existing topics lacking `organisation_rules_version: 3`. Source extraction hashes and sync cursors are preserved. The former overall 200-topic truncation is removed; per-batch bounds remain. All active historical evidence links survive re-extraction unless source deletion/revocation or a durable rejection removes them. Merge corrections replay aliases, redirect browsing homes and relationships, and persist `topic_redirects` in snapshots.

The CLI's reconciliation maps the legacy built-in `chief-of-staff-ontology.v1` assignment binding to the compatible v3 implementation; other custom pipeline pins are respected. It uses broker-authenticated scheduler APIs with the exact owner, saved bot and assignment-checked pipeline input. V1/v2 definitions and histories are preserved; v3 adapts to the installed session-only `flightdeckContext` restriction. Reconciliation preserves hourly cadence, disables only superseded Chief of Staff jobs for that workspace and retains their records/history. An identical second reconciliation is a no-op. No classification moves sources, routes tasks or dispatches work.

Meaningful events may carry `meaningful_event: {type: decision|change|incident|delivery, at, authority, source_refs, rationale}`. An extractor may propose an event only when a verified source has its original `source_event_at`; the engine supplies the time, never trusts a model-supplied timestamp. Message creation times are source-event times, not automatically meaningful events. Source edit/ingestion times remain separate, and old sources without an original event time remain unknown.

Source verification checkpoints are keyed by candidate base plus exact local content hash/revision, with at most 30 minutes of freshness; changing hashes invalidate a checkpoint. Each bounded pass and final publication still rechecks the live owner+agent channel ACLs. This bounds broker requests without claiming a multi-record transaction across source records. Classifications retain the exact reviewed source revision, so later source edits can be reported as drift. Historical evidence keeps its original `source_revision` and explanation; `source_current_revision` and classification provenance identify separately refreshed content. Re-extraction retains previous evidence revisions/explanations in `history` rather than silently attributing old text to a new revision. Supported broker signing is paced locally and preserves typed `retryAfterMs`; no rate-policy changes or signer substitution are needed.

Correction replay prunes unsupported organisation **after** applying the authoritative correction File. Losing any required role reference downgrades an inferred role to review, clears its dependent purpose/outcome/boundaries and queues re-review. Independently supported browsing homes, relationships, facets and meaningful events survive; each loses only assertions whose own references are unsupported. Unknown fields and evidence history remain intact. An explicit `set_kind` is the sole role exception: the engine verifies its actual correction ID, resolved topic and mapped role against the supplied authoritative correction list. It never trusts a snapshot's `human_confirmed` or `correction_id` alone. Replayed confirmed roles may have no surviving model source refs; their `correction_id` points to the durable authority. Wire validation permits that shape; correction projection supplies the authority check.

Extraction context includes the full compact current catalog when it fits the byte budget (including catalogs above 200 topics). Larger catalogs expose `catalog_coverage` with total/shown/completeness and use a source-relevant, batch-rotating shortlist. Stable identity and alias matching always use the entire prior snapshot. Preparatory source verification authorizes only selected source channels in each bounded pass; the final publication boundary revalidates all evidence channels even when record verification is cached.

### Sparse correction replay across refreshes

An optional additive root field preserves only raw records changed or removed by correction replay:

```json
{"correction_replay":{"schema_version":1,"topics":[],"evidence":[]}}
```

Overlay saved visible `topics` with sparse raw topics by stable `id`, and visible `evidence` with sparse raw links by `(topic_id, source_type, record_id)`, **raw wins**, then replay the actual authoritative correction File and prune unsupported assertions. The engine calculates this sparse seed from canonical raw/applied differences, including removed merge sources and rejected, reassigned or pinned evidence. It does not duplicate the whole ontology. This permits reject → refresh → pin → refresh to restore the original authorized link without new source extraction. Both visible and replay records are private to the same owner+agent cohort and are pruned on source deletion/revocation.

Known seed version 1 rejects malformed records, duplicate topic IDs, duplicate evidence source keys and dangling references after overlay. Unknown future versions retain the opaque root data and use visible arrays for reading, with an explicit restoration limitation; the engine refuses to overwrite an unsupported seed version. Older snapshots without a seed also fall back to visible arrays; restoring a previously omitted link then requires an engine refresh/history recovery. The existing 4 MiB envelope limit remains enforced without truncation.
