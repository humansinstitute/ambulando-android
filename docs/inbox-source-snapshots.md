# Inbox source snapshot and profile boundaries

The source snapshot port is prepared for a reusable backend capability. It does not enable generic file controls: `SourceSnapshots.approvedInstallations` is empty, and `SourceSnapshotApi` rejects an unapproved selection before making a network request. A draft catalogue or source implementation is not production approval or live availability.

## Explicit compatibility

Read-profile identity and storage identity are separate. `InboxProfiles` matches both version and checksum; discovery is a proposal for a subsequent verified capabilities read, not mutation authority. Current production support remains:

| Read / storage | Behavior |
| --- | --- |
| 1 / 1 | Existing watermark-only generic compatibility; no new inbox/file controls. |
| 2 / 2 | Approved exact profile-2 identities and both verified actor-private state partitions. |
| 2 / 3 | Fixture injection only; held in production. An older projection cannot expose a source alias it does not select. |
| 3 / 3 | Fixture injection only; held in production until the exact manifest/provider selections are approved. |
| Unknown or checksum drift | Hold; preserve pending requests and never fall back to typed inbox writes. |

Headerless discovery establishes storage identity first. A future supported profile is never probed on an incompatible storage declaration by guessing. An immutable old read profile does not prove that an installed client's own verifier will accept the newer storage identity. Rollout therefore needs actual old/new client checks and an explicit compatibility decision.

An uncertain queued mutation retains its method, path, serialized body, selected profile header and mutation ID. Older attempts lacking the profile field retain their original profile 2. Only an explicit row-CAS or insert rejection permits rebasing; the new request uses a new ID, preserves its selected profile and rechecks the original observed inbox token.

## Capturing retained revisions

The port uses the existing native signed transport and workspace/application boundary. The generic route is `POST /api/v5/workspaces/<workspace>/apps/<app>/sources/<alias>/snapshot`; the manifest alias selects an immutable approved provider. Registration, installation, descriptor SQL and arbitrary source queries are not client operations.

Each page contains a capture nonce `head`, revision-only rows, `after`, `complete`, `completeness: complete_retained` and `recovery: full_recapture`. Rows identify their `source_role` (`parent` or `child`), `source_id`, `parent_id`, exact positive decimal `revision` and boolean `deleted`. Parent and child UUID equality does not collapse their distinct identities.

The app validates every page against the same head, resource and context-generation fence, detects duplicate compound identities and stalled cursors, and enforces page/row limits. It includes retained tombstones and checks every revision and sum against signed 64-bit bounds. No row is published or reduced through floating-point arithmetic. A complete capture contains exactly one matching parent and returns the exact decimal sum of its parent and retained child revisions.

`head` is an opaque capture nonce. It is not an activity version, event cursor, delta token or replay sequence. Cold start, reconnect, expiry and source hints require bounded full recapture under the existing network owner. No additional timer, networking owner or journal is introduced.

## Materialization and authority

Only a validated complete capture can replace the local composite atomically. Source ACL, time, scope, channel and display metadata still come from independently authorized source projections; actor-private inbox rows never certify source access or location. An incomplete, denied, reset, expired, schema-changed, quota-limited or retention-incomplete capture withholds unsupported freshness rather than inventing a token or using visible-comment counts. Pending personal-state requests are preserved.

`complete_retained` describes the installation's retained baseline, not an unverifiable lifetime history. Future physical purge or retention-witness failure must hold recovery; a client must not silently reset or rebaseline the compatibility token.

The current generic UI also ignores cached file controls unless a supported typed route is explicitly known. Missing, malformed, generic or held routing leaves the file card visible without applying cached dismissal or exposing personal controls. Canonical cached state is retained for later recovery. Enabling an exact generic file control requires an approved selection, fresh validated capture, existing source authorization and coordinated native/web acceptance; a verified private state partition alone is insufficient.
