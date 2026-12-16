# NStack App Data (generic) families

Ambulando keeps every record family on the typed Flight Deck PG routes unless a workspace explicitly serves a family
through NStack App Data v5 (`docs/contract/app-data-v5.md` in the Tower repository). Application formats and business rules
stay in Ambulando; the schema worker's declarations (`ambulando/sol` `src/app-data`, manifest version 1, checksum pinned in
`AppDataFamily.MANIFEST_CHECKSUM`) are the table shapes. The client never invents a table.

## Families

Generic-capable (Stage 1, owner-only, actor-keyed): `personal_pin`, `resource_view_state`, `scope_order`. The feed families
are declared by the schema worker but Android has no feed feature. Everything else is typed and unchanged.

## Capability negotiation (per boundary and family)

`AppDataCapabilities` belongs to a workspace runtime (one complete boundary: origin, signer, application, workspace).
A family is generic only when

1. the Tower's public descriptor lists `app-data.v5` in the tower service's capabilities, **and**
2. `GET /api/v5/workspaces/{ws}/apps/{app}/capabilities` (read-only, no POST probe) reports that family's table bound
   `active` and `verified`, actor-keyed and owner-only. 404 `not_installed` means typed for every family.

A Tower without the descriptor capability (Home) is never sent a v5 request, not even a probe. Each family is decided from its own
table. Typed is only ever a definite answer on first contact: a successfully parsed descriptor without the capability (an unreadable, malformed or rejected descriptor is unresolved), 404 `not_installed`,
or a valid manifest that does not contain the family's table (so a manifest that activates only `resource_view_states` leaves
pins and scope order typed). On first contact 401/403/404 `unavailable`, 429, 5xx (including 503) and offline leave the workspace
unresolved (`AppDataError.Unresolved`). The runtime holds those families without a typed fallback, restores any previously persisted routes before starting remembered updates, and keeps cached personal records intact. Chat, uploads, member directory reads, Home refresh and unrelated event replay still proceed after the usual workspace access, identity and catch-up checks, without raising a workspace-wide error banner for held App Data families or unapproved Inbox storage profiles. Discovery has a five-second timeout and the workspace scheduler retries unresolved or held families after 1, 4 and 16 seconds (and again on manual Refresh). Successful recovery wakes queued writes and refreshes deferred personal families for that workspace.

Once a family has been generic it is never returned to typed. A refusal (401/403/404), the capability disappearing, `not_installed`,
a removed table, an unverified or inactive binding or a changed table shape make it `HELD`: reads and writes of that family wait
(retryable) and use neither route until a later answer confirms it generic again. A table that is present but not active and
verified, or differently shaped, holds even on first contact. A transport failure, 429 or 5xx keeps the earlier decision. Lookups name the workspace and
application and answer typed for any other. The runtime keeps the last answer in the partition (`appdata.routes:<workspace>`), so an offline restart does not
guess.

## Transport (`core/appdata`)

- Rows: `POST` insert (`expected_row_version` 0), `PATCH` update and `DELETE` tombstone with decimal-string versions and a
  client mutation id. The same plan is the same bytes, so a lost reply is answered from the receipt (`replayed`); the same
  id with a different body is refused (`mutation_id_reused`) and takes a fresh id.
- 409 with `conflict` carries the current visible row; the caller re-plans once against it and never forces.
- Atomic batch (1-100 rows, one receipt) for pin order and read positions; a server without the route is written one CAS row
  at a time.
- Reads: keyset `query` (200 per page, no offset), continuation restarts once on `reset_required`. `sync` supports snapshot,
  delta and reset (`access_changed`); a snapshot over 2,000 rows / 8 MB (413) is reported (`SnapshotTooLarge`), never trimmed.
  Runtime refreshes read the three small personal tables by keyset; the sync client is implemented and tested but no refresh
  path uses it yet.
- Statuses: 401/403 denied, 402 hosting blocked (reads still work; writes fail with a reason and can be retried), 404
  neutral unavailable, 409 refused, 413 too large, 422 constraint (permanent), 429 and 5xx retried.
- Only row, query, sync and batch routes of the boundary's own workspace and application can be signed; registration and
  manifest management are refused by `TowerOrigin` and by the boundary guard.

## Semantics carried over from typed

- Pin: unpin keeps the permanent row (`pinned = false`); a repin resets `order_position`. A row copied under another id is
  found by its natural key (resource type + id) and updated, never duplicated (a second row is a 422). Channel, scope and
  root hints that Tower derived for typed pins are filled from the local store.
- Pin order: the move names the row versions it was made against; any other version keeps the newer order and reports a
  conflict, exactly as `pin_order_conflict`.
- Read position: only ever raised (the typed server used GREATEST). The row needs scope and channel, which come from the
  stored view state; a resource this device has no location for yet is skipped until the inbox refresh teaches it.
- Scope order: one row per actor; save is a CAS update, another session's edit is a reported conflict.
- The generic view-state row has no activity or attention counters. Existing authorized `/resource-view-states` source
  reads supply those facts. Profile 1 retains the larger-watermark compatibility merge. Verified profile 2 takes all personal
  fields from canonical v5 rows, ignores new typed inbox computed fields, and joins only authorized sources. Failed source
  reads never replace stored counters with a watermark-only list. See [the app-owned inbox protocol](deck-inbox.md).

## Known client gaps

- Typed `file` pins have no generic `resource_type` value; they fail with `unsupported_pin_type` in a generic workspace.
- The locked, read-only background credential signs `GET` only, so generic families do not refresh while the app is locked.
- Live events: whether a generic write wakes other devices' event streams is a backend property not verified here.
- `personal_wapp` has no generic declaration, so Toolbox stays typed.
- The original Stage-1 families record but do not compare `manifest_sha256`. The new inbox feature separately verifies
  the exact approved profile-2 storage/read digest and both actor-private bindings; mismatches hold its queue.
- A 413 `snapshot_limit` is surfaced with the server limits and observed size and is never retried in a loop.
