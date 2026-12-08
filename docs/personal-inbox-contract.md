# Personal Inbox and Chief of Staff Processing Contract (v1)

This document freezes the shared Ambulando Personal Inbox contract (`org.ambulando.personal-inbox.v1`, additive tables in `ambulando-core-v1.json`) consumed by Android, Mac, Autopilot, and future Web/iPhone/Cloud runtimes.

## 1. Scope, channel, and privacy authority

- **Shared Inbox system scope:** One canonical workspace scope per `(workspace_id, app_npub)`:
  - Canonical UUIDv3 name: `ambulando.personal-inbox-scope.v1|<workspace_id>|<app_npub>`
  - Metadata: `{"system_key":"ambulando.inbox.scope","personal_inbox":{"schema_version":1,"kind":"scope"}}`
- **Private per-user Inbox channel:** One private system channel per `(workspace_id, app_npub, canonical_owner_npub)`:
  - Canonical UUIDv3 name: `ambulando.personal-inbox-channel.v1|<workspace_id>|<app_npub>|<owner_npub>`
  - Canonical binding UUIDv3 name: `ambulando.personal-inbox-binding.v1|<workspace_id>|<app_npub>|<owner_npub>`
  - Displayed simply as **Inbox** in navigation between **Home** and **Goals**; channel metadata carries `{"system_key":"ambulando.inbox.channel","personal_inbox":{"schema_version":1,"kind":"channel","owner_npub":"<owner_npub>","inbox_scope_id":"<scope_id>"}}`.
  - **Strict `Inbox > <canonical user npub>` parent containment with zero inherited permissions (`parent_resource_id = inbox_scope_id`, `inherit_permissions = []`)**:
    - Private Inbox channels MUST remain real child resources under the shared Inbox scope (`parent_resource_id = inbox_scope_id`, `inherit_permissions = []`), preserving NStack's authoritative containment graph. Never substitute root channels + metadata for scope containment.
    - **Reusable generic NStack capability (`app-member-private-child.v1`):** On `resource_create`, the creator/manager of a parent resource may opt into `allow_member_private_children = true` (v1 creation-time flag, default `false`). When enabled, any workspace member holding `resource.read` on that parent resource may call `resource_create` with `parent_resource_id = parent.id` and strictly `inherit_permissions = []`. NStack assigns `owner_actor_id = caller`, grants zero inherited read/write/manage to parent readers or parent managers, and grants the ordinary member zero `resource.manage` on the parent resource. Independent reusable consumers include Personal Inbox (`Inbox > <member npub>`) and team apps with member-private journals or portfolios under a shared parent container.
    - Direct grants on the child Inbox channel: the user is `owner_actor_id` (effective `read`, `write`, `manage`); the currently assigned Chief of Staff receives an explicit actor grant `read = true, write = true, manage = false` (contributor only). No other actors, groups, or workspace audiences are granted access.

## 2. Enforceable producer vs human policy split (server vs client boundaries)

All seven tables live inside the user's private Inbox channel container (`container_id = inbox_channel_id`):

| Table | Profile | Mutation policy | Key invariants |
| --- | --- | --- | --- |
| `inbox_bindings` | `MR` (history) | `ambulando.manage` | User-only writes; pins `owner_actor_id`, `assigned_cos_actor_id`, `assignment_revision`, `runtime_kind` (`autopilot` \| `cloud`), `skill_version`. |
| `capture_items` | `MR` (history) | `ambulando.manage` | User-only writes; `same_creator` FKs to `messages` and `threads`; immutable `captured_at` (FIFO order); monotonic `processing_generation`; `disposition` (`active` \| `processed` \| `archived`). |
| `capture_preparations` | `MR` (history) | `ambulando.write` (`update_own`/`delete_own` only) | CoS claims and updates its own preparation row with CAS and `assignment_revision` fencing; no actor can overwrite another actor's preparation. |
| `capture_proposals` | `IH` (immutable) | `ambulando.write` (insert only) | Append-only immutable proposal; carries `content_sha256` canonical digest, `assignment_revision`, `source_row_version`, secondary `interpretation`, optional `commentary_message_id`, Topics evidence, and coverage gaps. |
| `proposal_options` | `IH` (immutable) | `ambulando.write` (insert only) | `same_creator` FK to `capture_proposals`; numbered `presentation_order` (1 = recommendation), extensible negotiated `action_kind` + `payload_version`, exact `prepared_body`, `prepared_mentions_json`, destination fields, and `is_chat_handoff`. |
| `capture_selections` | `IH` (immutable) | `ambulando.manage` (insert only) | User-only immutable selection; `UNIQUE(capture_item_id, processing_generation)` and `UNIQUE(operation_id)`; pins `proposal_content_sha256`, `option_key`, full `selected_outgoing_body`, `selected_mentions_json`, `signed_instruction_event_json`, `outgoing_body_sha256`, `signed_event_id`. CoS cannot forge a selection. |
| `capture_handoffs` | `MR` (history) | `ambulando.manage` | User-only receipt tracking `pending` \| `uncertain` \| `confirmed` \| `failed`, canonical destination IDs, and `completed_at`. |

**Explicit enforcement boundary (do not overclaim):**

- **Server-enforced by NStack PostgreSQL:**
  - Third workspace members and workspace managers cannot read, list, sync, or mutate another member's private Inbox channel (`owner_actor_id = member`, `inherit_permissions = []`).
  - Contributors (`read + write`, no `manage`) are rejected by `nstack_app.assert_manage_mutation` on `inbox_bindings`, `capture_items`, `capture_selections`, and `capture_handoffs`.
  - Revoked CoS actors removed from `resource_grants` immediately lose all read/write access.
  - Immutable (`IH`) proposals, options, and selections cannot be mutated or deleted; `same_creator` FK binds `proposal_options` to the proposal's server-stamped `created_by_actor_id`.
  - `UNIQUE(capture_item_id, processing_generation)` + atomic `/resources/transaction` enforces one selection per generation across concurrent devices.
- **Authoritatively verified by every client & runtime reader (required because `ambulando.write` allows any explicit channel contributor to insert producer rows with caller-supplied columns):**
  - Reject any `capture_preparations` or `capture_proposals` row whose server-stamped `created_by_actor_id` does not equal `inbox_bindings.assigned_cos_actor_id`.
  - Reject any row whose `preparing_actor_npub` / `assigned_producer_npub` does not match the directory actor for `created_by_actor_id`.
  - Reject any row whose `assignment_revision` does not equal the current `inbox_bindings.assignment_revision` (blocks stale or regranted old-revision publications).
  - Reject any proposal whose `processing_generation` or `source_row_version` does not match the current `capture_items` row or whose recomputed `content_sha256` differs.
  - Retain full exact `selected_outgoing_body`, `selected_mentions_json`, and `signed_instruction_event_json` on `capture_selections` plus frozen transaction bytes in `FreshCoreSqliteIntentStore` so recovery never relies on a digest alone.

## 3. Canonical proposal digest (`content_sha256`)

Both producers (Autopilot/Cloud) and consumers (Android/Mac/Web) compute `content_sha256` as lowercase hex SHA-256 of canonical UTF-8 JSON (keys sorted lexicographically, no insignificant whitespace) over:

```json
{
  "assignment_revision": "1",
  "capture_item_id": "<uuid>",
  "contract_version": 1,
  "coverage_gaps": [],
  "interpretation": "<trimmed string>",
  "options": [
    {
      "action_kind": "send_channel_message",
      "action_payload": {},
      "destination_channel_id": "<uuid or null>",
      "destination_label": "<label>",
      "destination_scope_id": "<uuid or null>",
      "destination_thread_id": "<uuid or null>",
      "is_chat_handoff": false,
      "is_recommendation": true,
      "label": "<button label>",
      "option_key": "opt_1",
      "payload_version": 1,
      "preconditions": {},
      "prepared_body": "<exact prepared outgoing text>",
      "prepared_mentions": [
        { "label": "Rick", "npub": "npub1...", "type": "agent" }
      ],
      "presentation_order": 1,
      "rationale": "<optional rationale or null>",
      "referenced_sources": []
    }
  ],
  "processing_generation": "1",
  "skill_version": "processing-inbox.v1",
  "source_message_id": "<uuid>",
  "source_row_version": "1",
  "topics_evidence": []
}
```

## 4. Extensible action envelope & validation rules

Supported v1 `action_kind` values (all `payload_version = 1`):

1. `send_channel_message` — Human signs and posts `prepared_body` (with matching visible `@[Label](mention:agent:<npub>)` and structured `prepared_mentions`) to `destination_channel_id` (new thread when `destination_thread_id` is null, or reply in `destination_thread_id`).
2. `send_cos_dm_thread` — Human signs and posts a contextual new thread into the canonical viewer + assigned CoS DM (`FreshCoreCanonicalIds.directMessage(workspace, app, [viewerNpub, cosNpub])`), creating the canonical DM if absent.
3. `archive_capture` — User intentionally archives/dismisses the capture without sending an outgoing message.

Any unknown `action_kind` or unsupported `payload_version != 1` MUST be rejected explicitly with a clear unsupported-payload state; clients never coerce unknown payloads into a fallback action or execute arbitrary code.

## 5. Atomic selection, signing, and recovery

- **Human signing:** The client signs the exact outgoing kind-33358 message at selection time using the human signer. Bots never sign as the human.
- **Atomic fresh-core transaction:** One `/resources/transaction` with frozen `client_mutation_id` (stored in `FreshCoreSqliteIntentStore` before dispatch) atomically executes:
  1. `row_insert` into `capture_selections` (`UNIQUE(capture_item_id, processing_generation)`)
  2. Destination creation (`threads`, `messages`, `message_signatures`, `message_mentions` in `destination_channel_id`, plus canonical DM creation ops if `send_cos_dm_thread` and DM does not yet exist)
  3. `row_insert` into `capture_handoffs` (`status = "confirmed"`)
  4. `row_update` on `capture_items` (`expected_row_version` CAS, `disposition = "processed"`, `active_selection_id`, `active_handoff_id`, `processed_at`)
- **Two-device race:** PostgreSQL enforces `UNIQUE(capture_item_id, processing_generation)` on `capture_selections` and CAS on `capture_items`; the second device rolls back completely with zero duplicate destination messages.
- **Timeout after server commit / crash recovery:** Replaying the frozen `client_mutation_id` replays the saved server transaction receipt without creating a duplicate destination.
- **Stale proposal / revoked destination:** A changed `source_row_version`, changed `processing_generation`, mismatched `content_sha256`, or denied destination rolls back cleanly and keeps the capture active and recoverable.

## 6. FIFO ordering & UI presentation rules

- Active Inbox displays `disposition = "active"` items across all preparation states (`awaiting`, `claimed`, `preparing`, `ready`, `submitting`, `failed`, `expired`, `unassigned`) sorted strictly by `(captured_at ASC, id ASC)`. New captures join the bottom; preparation completion never reorders cards. No age cutoff applies.
- Original capture text and numbered next-step option buttons dominate the card; Option 1 is the recommendation; agent commentary/interpretation is secondary.
- Prepared destination, outgoing instruction text, and structured routing mentions are inspectable; tapping an option executes immediately without a second confirmation dialog.
- Chat icon executes a `send_cos_dm_thread` handoff and moves the capture to Processed only upon confirmed delivery.
- Processed history (`disposition = "processed"`) preserves source capture, selected proposal/option, receipt, and destination link, and is searchable locally.

## 7. Runtime dispatch & structured completion

- Captures include a structured signed `message_mentions` entry for the currently bound CoS (`mention_kind = "agent"`). Channel name alone never triggers dispatch.
- Exactly one runtime (`autopilot` or `cloud`) is pinned in `inbox_bindings.runtime_kind`; never dispatch both for the same item.
- Agent replies, preparation status updates, and proposal inserts never recursively trigger new capture processing.
- In Autopilot (`src/ambulando/session-dispatch.ts`), Inbox captures run in `structured_inbox_proposal` completion mode with the `processing-inbox` skill: on completion, Autopilot validates the structured proposal against this contract, computes/verifies `content_sha256`, persists `capture_proposals` + `proposal_options` + `capture_preparations(status="ready")` via generic app-data transactions, reads back the persisted rows to verify, and does NOT post raw proposal JSON as a normal chat reply.
- **Cloud runtime status:** `wca-nstack` (`wmcloud` / `ambulando-agents-public`) currently supports legacy `/api/v4/flightdeck-pg` chat replies only and does not yet implement generic `/api/v5/app-data` consumption or structured proposal persistence; this is tracked as an explicit compatibility gate on the feature task.

## 8. Client ownership, local isolation and delivery

These rules apply to every Ambulando client (Android reference: `FreshCorePersonalInboxEngine`, `PersonalInboxStore`).

- **Only the viewer's canonical records:** local reads take `PersonalInboxKeys(workspace_id, canonical binding id, canonical channel id)` derived from the exact boundary signer. A newer or readable foreign binding, or a capture in another container, never becomes or joins this Inbox.
- **Ownership proof before use:** before adopting an existing binding, reassigning, or signing a selection, verify from `/resources/graph` that the canonical channel's `owner_actor_id` is the viewer's actor, `parent_resource_id` is the shared Inbox scope and `inherit_permissions` is empty (a missing field fails), that a visible scope is a root with `allow_member_private_children`, and that the binding row was created by the viewer's actor in that channel with matching owner fields. The channel's direct grants (`GET /resources/{id}/grants`, readable with `resource.manage`) may name only the owner and the currently assigned Chief of Staff as a contributor without manage. Row metadata alone is never authority. Failure is closed: queued local captures stay queued and nothing is written.
- **One Chief of Staff per user per workspace:** the Settings > Chief of Staff assignment is the only place an agent is chosen. The Inbox derives its Chief of Staff from that cached assignment (`PersonalInboxChiefOfStaff.derive`), so it is present offline and after relaunch, and never shows an agent picker or asks to assign again. `inbox_bindings` only mirrors the assignment: a missing binding is provisioned from it and a conflicting legacy binding is reconciled to it through the existing atomic reassignment (previous grant revoked, `assignment_revision` bumped). An unknown assignment (not loaded, another workspace's, cleared on access loss) leaves the existing binding untouched; only an explicit Settings unassignment unassigns the Inbox. With no assignment the Inbox points to Settings. Captures are never touched by any of this.
- **Persisted states are manifest values only:** `provisioning_state` is `unassigned` without a CoS and `active` with one; an assigned CoS without a runtime is derived from `runtime_kind = null` ("runtime setup required").
- **Delivery:** queued and uncertain operations drain through the workspace runtime's own write-gated scheduler (after validation, every sender kick, and each successful foreground catch-up), never while the workspace is paused, one drain per boundary at a time, always replaying the persisted operation ID. A drain failure leaves rows for the next kick and never closes the workspace's write gate.
- **Capture:** the capture modal closes only after the local write commits; while saving a second submit is refused, and a failed local write keeps the text with the reason. Every action captures the exact runtime (boundary, partition, scheduler) when tapped.
- **Chat handoff:** after a confirmed `send_cos_dm_thread` handoff, the client opens the destination conversation only if the originating Inbox is still in front of the same boundary; a later or offline confirmation stays in Processed history.
- **Runtime connection:** an Autopilot Chief of Staff is connected to an Inbox through the existing agent enrollment run on the viewer's own Inbox channel with contribution access (channel grant, producer child resource, `autopilot_connections`, `workspace_agents` roster and the host plan/approval receipt). The binding's CoS and `runtime_kind = autopilot` are written only after that receipt, from the reviewed agent. A runtime counts as connected only when the roster has a non-archived row in the Inbox channel for the assigned CoS with a producer and `fresh_runtime_verified`; otherwise the client shows "not connected to this Inbox" with Connect (never an assignment request), and the enrollment is accepted only for the workspace's own Chief of Staff. An enrollment on another channel does not connect the Inbox.
- **Navigation:** Inbox appears in navigation only as its own destination. Clients leave the canonical shared Inbox scope (matched by canonical id, never by name) and its private `<npub>` channels out of ordinary scope/channel lists, pickers and Deck; the records remain stored, synced and available to the Inbox screen and its agent.
- **Retry:** Retry on a card whose current preparation failed or expired (nothing local pending) records one owner re-preparation operation that CAS-advances `capture_items.processing_generation` and clears `active_proposal_id`, keeping the original message, body, source revision, capture time and history; the runtime prepares the new generation. Live binding, capture and preparation are re-read first; a moved generation or assignment, a remote selection/handoff, an active preparation or a commit conflict refreshes instead of advancing again. The operation is frozen before sending, so a lost answer replays it and two devices advance once. A local capture or selection operation is only ever reconciled with its exact operation and payload, never re-prepared.

## 9. Quick Capture tagging (context only)

Typing `@` in Quick Capture opens the chat composer's own picker over the selected workspace's authorized local rows
(people, agents, documents, tasks, threads, channels, scopes, files); a pick inserts `@Label` and is saved as a canonical
`@[Label](mention:type:id)` token in the capture body. The durable outbox payload carries that text as `raw_text` plus a
`references: [{type,id,label}]` list derived from the tokens (`PersonalInboxProtocol.captureOutboxPayload`), so a retried
or restored capture is sent exactly as saved; the human-signed message body is the same text, so the signature covers the
references. Both engines read `raw_text`; `references` is derived data and never widens what is sent.

Authority: the structured `mentions` sent with a capture stay ONLY the bound Chief of Staff. Tagged people and agents are
context in the signed body: they are never added to the routing list or dispatched, and the CoS is not tagged twice
when the user tagged it by hand (detected by npub, under any label). The modal says so ("<Agent> is tagged as context
only. <CoS> receives this capture; no other agent is run."). Suggestions and Capture are disabled once the selected
workspace/boundary is no longer the Inbox's, so no tag crosses workspaces; a failed save keeps the text and tags. Cards
show `@Name` (`friendlyCaptureBody`); search still runs over the stored body. No schema, grant or service change.
