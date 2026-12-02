# Inbox source snapshot and profile boundaries

The source snapshot integration uses the existing sync service, durable write queue and Home/Deck cards. Production generic file controls remain held: `SourceSnapshots.approvedInstallations` is empty, and `SourceSnapshotApi` rejects an unapproved selection before making a network request. A draft catalogue or source implementation is not production approval or live availability.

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

Missing, malformed or held routing leaves a neutral file card. A supported typed route preserves its existing behavior. A generic route applies private flags and exposes controls only with a fresh, complete source observation for the current authorized file revision. Canonical cached state is retained for later recovery. Enabling an exact generic file control requires an approved selection, fresh validated capture, existing source authorization and coordinated native/web acceptance; a verified private state partition alone is insufficient.


## Android owner and freshness

`WorkspaceSync.refreshFileInbox` enqueues separate per-file jobs in the existing bounded scheduler after the base inbox state commits. It uses the same five-day card clock and selected context as Home/Deck, and the existing authorized file metadata read. There is no fixed first-eight starvation cutoff. Every eligible card can be scheduled; one unavailable file does not block the base thread/task/document projection.

The complete-head evidence and joined state commit in one local transaction. Process-local leases cannot be restored by a cold start from cached state. Hints invalidate leases before materialization; reconnect and foreground refresh invalidate before recovery. A hint while waiting for SQLite prevents lease activation. Expiry, parent revision mismatch, denied access and capture errors keep a neutral card while retaining canonical private flags and queued requests. Leases last at most one minute and actions revalidate them; no independent timer/network owner is added.

A file action persists the rendered activity, observed inbox token and exact source selection. New planning and rebasing need a compatible fresh capture. Already-frozen uncertain attempts retain their original bytes, path, method, profile and mutation ID during a hold and replay exactly after recovery. File bulk-read queue groups are separate from other resources so a held file batch cannot block a task read.

Successful rendering of a current image, PDF or text preview calls the actual-view hook. Merely listing, navigating, downloading, opening a historical version or failing to decode does not. It clears a covered explicit unread override even if the viewed watermark is unchanged, through the canonical file partition and shared app planner.

Constructor injection admits the draft profile/provider solely in isolated fixtures. No setting, intent or production allowlist admits it. Source preparation, local synthetic tests, signed-device fixtures and real live acceptance are separate evidence gates.
