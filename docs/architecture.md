# Ambulando for Android: architecture

Ambulando for Android is a native Kotlin client for Ambulando (Wingman Flight Deck) workspaces. It mirrors the native
iPhone app: screens are native Jetpack Compose drawing from an on-device SQLite store, and a single sync engine is the
only owner of network work against the existing Tower HTTPS + NIP-98 API. It adds no backend routes and changes no
shared schema. Web content appears only where the iPhone app also uses it (see §6).

This document describes the design. What is implemented and how it was verified is recorded feature by feature in
[parity-matrix.md](parity-matrix.md); a design statement here is not a claim that the feature is delivered.

## 1. Modules

| Module | Contents |
| --- | --- |
| `core` | Pure Kotlin/JVM, no Android dependencies, unit-tested on the JVM: Nostr keys and events (NIP-01, NIP-19, BIP-340 over libsecp256k1), NIP-98 request signing over exact body bytes, kind 33358 message instruction signatures, the identity vault's sealing logic, the Tower client, record types, the SQLite store, the sync engine, outbox and write queue, document model and Markdown, canvas/board parsing, browser policy and the NIP-07 broker, profile resolution, Deck projection |
| `app` | Android: Compose UI and theme, Android Keystore secret stores, WorkManager background refresh, WebView hosts (in-app browser, sandboxed HTML artefacts, embedded editors), photo privacy stripping, file picking and sharing |
| `web-editors` | The web client's Excalidraw board editor and Tiptap document editor pages, built with bun into the APK's assets |

The same bundled SQLite (`androidx.sqlite` bundled driver, FTS5 included) runs on Android and in JVM tests, so store
and sync tests exercise the real engine.

## 2. Identity and signing

- The user explicitly imports their own `nsec`. The app never searches for, reads or exports keys held elsewhere.
- The secret is sealed with the user's PIN (PBKDF2-HMAC-SHA256, 210,000 iterations) together with a per-install
  secret; the per-install secret is itself sealed by a non-exportable AES-256-GCM key in the **Android Keystore**
  (StrongBox when the device has one). Only ciphertext is written to app storage, and app data is excluded from cloud
  backup and device transfer.
- After a PIN unlock the app stays unlocked on this device until **Lock now**, through a session copy sealed by a
  Keystore key that requires the device to be unlocked. Lock now, removing the identity and disconnecting revoke it
  fail-closed (a revocation marker is written before the key is deleted).
- *Refresh while locked* (off by default) keeps a separate sealed copy usable only under an app-enforced policy: NIP-98
  `GET` requests to the pinned Tower origin for the pinned workspaces. It is not a cryptographically limited key.
- Every Tower request carries a fresh NIP-98 event (kind 27235) over the exact URL, uppercase method and the SHA-256 of
  the exact body bytes sent. Redirects are refused; HTTPS and canonical peer-bound FIPS origins are accepted through separate scoped transports; no transport fallback is allowed.
- Chat sends carry a kind 33358 instruction signature over the exact trimmed body with workspace, channel and thread
  tags. The request is frozen once signed and resent unchanged under the same `client_request_id`, so Tower replays
  instead of duplicating.

## 3. Store and isolation

- A **catalog** database (`Store/ambulando.sqlite`) holds connections, discovered workspace lists, workspace preferences and
  global settings. Content, drafts, the outbox and the write queue live in **one SQLite partition per boundary** (normalised
  Tower origin, signer, application namespace, workspace id), opened by a store pool, with the same schema as before: every
  record row is keyed `(workspace_id, id)` inside its own file and keeps Tower's canonical JSON beside its indexed columns, so
  unknown fields survive round trips and migrations. This replaces the earlier single database per install so that identical
  workspace ids on two Towers or identities can never collide; see [multi-workspace-storage.md](multi-workspace-storage.md)
  for the migration, ownership and recovery policy. The catalog's legacy content is a frozen backup, never a fallback.
- Upserts are guarded by `row_version`: an older version never overwrites a newer one.
- Connection rows bind origin, workspace, `app_npub` and signer; a different identity cannot write under another
  identity's connection, and a partition is only ever opened by the exact boundary that owns it.
- **Access loss is non-destructive.** When a scope, channel, record or whole workspace stops being visible, records this
  device already received while authorized stay readable, marked as no longer available, and no further reads, writes or
  leases are made for them (the workspace's write gate closes at once); pending local work stays queued for recovery. Tower
  enforces future access. Records Tower reports as deleted are removed, and notification text is purged or redacted under its
  own stricter rules. (The iPhone app removes local copies on access loss; this is a deliberate difference.)

## 4. Sync

`SyncEngine` is the only network owner, shared by every enabled workspace. Jobs are keyed and coalesced, cancellable,
bounded in concurrency, and backed off exponentially on failure; priorities are `user` (a send, opening a thread),
`visible` and `background`, with one slot reserved for non-background work. Each workspace **runtime** reaches the engine
through a scoped view: its keys are namespaced by boundary, equal-priority work rotates between workspaces, one Tower cannot
occupy every slot, its status shows only its own jobs, and pausing it cancels only its own work. Read and write **gates** close
synchronously on pause and re-open only after the exact workspace is revalidated and its cursor caught up. Screens observe
the store and never call the network.

- Foreground: for every enabled workspace, a bounded event catch-up from its durable cursor, then Tower's SSE stream
  (one per enabled workspace), applied in small batches with tombstones and targeted reads. Only the workspace in front also
  refreshes its task, document and file lists.
- Background: WorkManager periodic work (at least 15 minutes apart, scheduled by Android) runs the same catch-up jobs
  at background priority; enabled workspaces take turns within the window, starting from a rotating position. Unsent messages and changes are sent only while the identity is unlocked. There is no
  background SSE. Ordinary HTTPS refresh has no keep-alive service; the explicitly user-started bundled FIPS VPN has its required foreground service.
- Offline: chat sends go through a durable outbox and every other change through a durable write queue; both survive
  process death, retry with backoff, keep per-conversation/per-record order, and show unsent, retrying, failed and
  conflict states.

## 5. Navigation

Several workspaces can be enabled at once (the chooser groups them by Tower and adds another Tower with the same unlocked
identity). Each enabled workspace has its own Home, scopes, channels, collapse state, order and saved colour; with more than
one enabled, the sidebar stacks them under shared **Unread & Active** rows that keep their source workspace in their label and
accessibility description, the header takes a faint 12% tint of the workspace in front and the composer says "Working in
<workspace>". Colour supplements the name and never decides routing: every action carries the full boundary. The
**Workspace → Scope → Channel** context of the workspace in front is used by Chat, Tasks, Docs and Files; it, the open section
and each section's record stack are saved per boundary in that workspace's partition and restored during workspace
switches and Activity recreation. Ordinary cold startup opens Home; see
[startup navigation](startup-navigation.md).
A bottom section bar follows the web client's mobile order: Deck, Chat, Tasks, Docs, Files, Agents and Context (optional),
with Apps in the workspace sidebar after Routines and before Solo (the saved `toolbox` route key remains supported). Inbox, Search and pins span the workspace in front and move the context when a result is opened. Conversations open in
a focused thread view over the current section. The whole connected screen is rebuilt when the workspace in front changes, so
no remembered state, query or editor can follow a switch into another workspace.

## 6. Web content

- **In-app browser:** HTTPS-only tabs in their own WebView profile. `window.nostr` (NIP-07) is answered only for the top
  frame of the page's committed origin; a site must be allowed to see the public key, every signature is shown for
  approval, and only sign-in kinds (22242, 27235) can be allowed until the app locks. Locking cancels and refuses all
  requests. The key never enters the page; NIP-04/44 encryption is not offered.
- **HTML artefacts:** a labelled view with no script bridge, no network and no navigation.
- **Embedded editors:** the board and document editors are served from the app's assets, have no network, signer or
  `window.nostr`, and talk to the app only through an origin-scoped message bridge.

## 7. Platform limits

- Background execution is opportunistic and decided by Android.
- FCM OS notifications require actual Firebase Android config, matching Tower delivery and permission; see [setup](android-push-setup.md). Generic locked/cold presentation needs no background credential. Taps wait for unlock and an authoritative fetch. The inbox works without push.
- FIPS HTTP/SSE uses the bundled app-owned VPN or an explicitly selected shared provider; see [direct FIPS transport](direct-fips-transport.md). Embedded-browser FIPS and background consent acquisition remain unavailable.

## 8. Notifications

Tower owns one durable, actor-private notification inbox per workspace (`org.wingman.notification.item` v1, shared by
every consuming app). Android reads it through the same single sync owner as everything else:

- **Store.** `notification_items` and `notification_sync` are private to the connection (origin + signer) and go with it on
  disconnect. Only the inbox partition is hydrated by default; the archive is loaded on demand and dropped with the cursor.
- **Read path.** A keyed `notifications:<w>` engine job. Cold start pages `items?view=inbox`, takes the first page's `head_seq`
  as the snapshot sequence and replays `changes?after_seq=` from it. The snapshot is resumable: each page is stored with its
  continuation cursor, the snapshot sequence and a generation, a job reads a bounded number of pages and hands the rest to a
  following job, and nothing is declared complete (and no replay starts) until the last page is stored; `local_seq` moves only to a delivered page's
  `through_seq`, in the transaction that applied the page. `410 reset_required` forgets the cursor and starts over.
  The event stream's `notification_item` event is a content-free hint that schedules the job; `changes` is the authority.
  Redelivery is expected and idempotent (`change_seq`, then `row_version`).
- **Write path.** Read/dismiss/archive and bulk changes use the durable write queue with a `mutation_id`, the
  `expected_row_version` and `observed_change_seq` of the row as it was drawn (never a later lookup), and an optimistic overlay kept apart from server state.
  `state_conflict` adopts Tower's item and drops the tap (activity folded in after the user looked is never acknowledged
  by an older tap). A changed request under a used `mutation_id` is a rejection, shown to the user. Bulk changes are
  bounded by `up_to_seq`.
- **Per-app view (wire v1.1).** Every list, count, change page and bulk selector carries `client_app_id=ambulando`, a
  presentation filter and never access authority: Tower returns what this app may show (audience, and the person's inbox
  rules for this app), and the unread badge uses the same predicate as the list. Read state is shared with other apps. The
  first snapshot page's `rules_revision` is stored with the snapshot and sent with `changes`; a `410 reset_required` (or a
  page/count under a different revision) starts over from a new snapshot and Settings reads the rules again. A page that
  filtered everything may advance `through_seq` to the head; one that claims more without moving is refused.
- **Rules (preferences).** Category switches write the app-specific key (`client_app_id=ambulando`, never the wildcard,
  which would change other apps) by per-key compare-and-set: each entry carries `expected_row_version`, the exact key's
  `row_version` from the last read (0 only when absent; a `default` row is kept and its version still counts). Writes are
  all-or-nothing; `409 rules_conflict` adopts every current rule and the revision, shows a note and leaves the choice to the
  person, whose retry uses a new `mutation_id`. A reused id with a different body is a rejection.
- **Resource viewed, notification read and feed state stay separate.** Inbox actions never write view state; opening a
  record uses the existing view-state flow, and Tower derives notification read from it.
- **Redaction and access.** An unavailable item shows no text and cannot be opened; a content-free tombstone removes the
  row; a 403 purges stored notification text for that workspace; a missing route (older Tower) is reported as unsupported.
- **Phone push.** FCM uses purpose-only notification text and generic routing hints; authenticated reads happen on tap after unlock. The client never follows a payload origin or record URL. Canonical installation/transport enrollment is scoped to the saved connection, signer and workspace; generic OS alerts, per-device opt-out, renewal and cold-tap validation use that binding. Source/tests do not imply configured live delivery. Quiet hours are not offered.

## 9. Workspace administration

Members, groups, channel and scope access, app delegations, installations, managed-app activation and publishing grants are
managed from Manage Workspace through the same typed Tower routes the iPhone and web clients use (see
[workspace-administration.md](workspace-administration.md)); nothing new is added to the backend.

- **Online and confirmed.** Administration requests are never queued, replayed or retried automatically. A form's entries are kept per
  boundary on the device and are written before a request is sent.
- **Fresh, exact authority.** Every write re-reads `/me`; anyone who is not an administrator is checked against the exact resource just
  read (the channel's grants, the scope's `can_manage` and revision with its edit lease, the installation's delegations). Cached lists draw
  screens and are never authority; a failed read leaves controls off.
- **One boundary per screen.** A `WorkspaceAdministrator` belongs to one workspace runtime: its guarded read and write-gated transports,
  scoped scheduler and partition. It asks whether its boundary is still in front before each step and again before sending, so a
  workspace switch stops a write and a late reply changes no other workspace's screen.
- **Autopilot activation.** The only non-Tower hosts a signed request may reach are the HTTPS Autopilot origin the person types and
  confirms, and only at two exact paths (`/api/wapps/activation-catalog`, `/api/wapps/install-intents/process`).


### Private NSite discovery

The workspace runtime schedules discovery when the signed write gate opens and after local installation. The existing installed list in SQLite is the durable source for additive backfill. The client lists private rows in `ambulando_nsite_installs_v1` with the workspace app npub and the authenticated owner filter. It creates missing rows only. An occupied ID is never overwritten, even if the payload is incompatible. A failed or uncertain create is reconciled by listing again on the next resume. Fresh Core passes this exact collection through the signed v4 route. Discovery and each create require a signed workspace encryption state reporting standard mode and a separate sync encryption response reporting disabled. Missing or ambiguous responses stop sync.

The row ID is lowercase hex SHA-256 over UTF-8 `ownerNpub-workspaceUUID-fileUUID`, with lowercase UUIDs. Schema 1 stores `workspace_id`, `file_id`, `channel_id`, `title`, `alias`, numeric File row `revision`, lowercase ZIP `sha256` and optional immutable `version_id`. Neither the ZIP nor the local browser profile, signing decisions or keys are in the row.

Apps observes local state. Local installations take precedence. Removing a site records a device-local suppression marker in the same transaction as the selection change. Reinstalling from Files clears the marker. Opening a discovered link first checks File access and source metadata. A changed revision or digest requires a separate decision to review the current File. Only explicit local confirmation after package verification and another File check can create an installation and launch the app. Known File or channel revocations hide links. Existing installations continue using their own checked archive and approval scope.

### Signed account profile mailbox

The Android editor requires a compatible signed host. For the signed path, the existing account SyncEngine job reads the owner-encrypted v2 directory for a single home. It suppresses v2 profile uploads and requires an agent-signed v3 snapshot matching that home, origin, signer and an enabled workspace/application pair. The account slot is shared across memberships. Switching views cannot rewrite the signed target.

The local encrypted draft is the outbox entry. Its owner signature covers the reviewed profile, public picture URL, host base, request and next command revision. A retry reuses those bytes. Commands expire after 24 hours. Older signatures remain readable for history. The host snapshot and command have independent revision counters. A successful private-record write only indicates delivery. Applied status requires the matching signed agent receipt and exact values. A different base without that receipt requires review.

The profile protocol gives no authority for process control, access grants, spending, credentials or runtime settings. Those require independently verified capabilities and host enforcement.

Runtime commands use a separate command slot (`c_` with the profile suffix) and agent report (`r_` with the snapshot suffix). They use the same signed domain, with a separate base and revision stream. The editor takes installed CLIs, confirmed models, trusted authors and exact folder paths from the signed report. The owner can select a member from the enrolled workspace or enter an exact host project path. The host must verify live membership and canonical directory access before granting permissions. The first trusted author must be the direct account owner. Stale reports disable controls and commands expire after 180 seconds. A new command requires a fresh owner action. Readback verifies the setting associated with each action, including desired process state. Actual connection state is displayed independently.

Only explicit spending requests continue through the independent v2 payer authority checks. A v3 edit cannot carry a spending request. Run `./gradlew :core:test --tests '*AgentManagementTest'` for the fixture workflow. It uses ephemeral identities, Swift profile vectors and simulated NStack private records.

Changes to folder, internet and trusted-author permissions affect the agent on its host. They cannot grant NStack membership, workspace row access, encryption keys or additional spending authority. Choosing a model can consume previously approved credit on later tasks. A compatible home Mac must be unlocked with the helper running and the relevant workspace enrolled. New workspace enrolments, secret entry and operating system permission changes require that host.
