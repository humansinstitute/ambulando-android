# Deck inbox, Activity and Home Latest updates

Deck's Inbox and Home's Latest updates use the same cards (`DeckInbox.load`, `DeckActivity.inbox`). Deck follows the selected scope/channel; Home remains the workspace overview. The latest five days are inclusive, newest first with stable ID ties. Future and unreadable timestamps are excluded from this bounded feed. Activity retains full history and ignores personal dismissal. Thread/channel source labels give context without changing the scope/channel hierarchy, Home/Goals shortcuts or Docs/editor.

## Personal controls

Home and Deck update cards show Done, Pin and Mark unread directly, in that order, in a horizontal row below the full-width text. Inbox actions appear only on supported cards; an inapplicable action stays visible but disabled (for example Mark unread on an already unread card, or Done on a dismissed card). Each has a 48dp target and an accessible label with a hover/long-press tooltip. Existing task completion and Mark read actions remain separate.

Done dismisses the viewer's card through the activity version they saw. It never completes, archives or deletes the source, advances the read cursor, or changes another actor's state. Undo restores dismissal; Mark unread stores an explicit override and restores the card. An actual view advances the watermark and clears a covered override, including when the watermark is unchanged. A nonnull override remains unread even after an older client advances the watermark. Dismissal survives viewing and newer source activity resurfaces the card.

Home and Deck read the same materialized state. Optimistic changes appear immediately, are confirmed through the existing durable write queue, and produce no version bump for a no-op. The six-second Undo is offered only while its card remains dismissed.

## Generic profile 2

The feature belongs to Ambulando. `InboxCommands` mirrors the shared sol planner and authorized-source join. `InboxProtocol` verifies exact approved digest `a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf`, storage/read profile 2 and both active, verified actor/owner-only bindings: `resource_view_states` and `file_resource_view_states`.

The existing workspace sync/write owner reads both canonical v5 partitions in bounded pages, and commits the complete result through the local store. A failed, reset or access-changed snapshot does not replace the last complete cache or delete queued requests. Existing source activity/attention reads remain authorized source projections. New typed inbox fields are ignored for the activated generic feature; the all-type projection needs no second file-filter request. State never establishes source access, source location or activity. Only independently authorized source rows are joined; state-only rows are not materialized into cards.

Commands retain the rendered activity and inbox token. The app plans POST-at-version-zero or PATCH-at-exact-row-version, retaining imported row IDs and unknown fields. Counters use canonical decimal strings within signed 64-bit range; the inbox token is bounded int32. The observed inbox token is independent of row CAS: a changed token conflicts; an unrelated watermark change may rebase with a new mutation ID. Natural-key insertion races reread the existing identity.

Before sending, the existing actor-partition queue durably stores the method, path, serialized body and mutation ID. Uncertain replies retry those exact bytes/ID. Only an explicit row-CAS/insert rejection permits replanning with a fresh ID. Profile/binding failures hold the request and never select typed inbox PUT as a fallback. The queue and materialization remain within each existing workspace/identity/application boundary; no second networking service or journal is introduced. Current refresh uses bounded full queries under existing sync invalidation/reconnect, rather than claiming a new exact delta protocol.

Owner-only state is private preference storage, not server-enforced source/future-reference validity. It cannot grant source access or write another actor's state. Do not describe app validation as a server integrity guarantee.

## Compatibility and files

Unactivated typed workspaces retain their existing supported routes and controls. A definite profile-1 storage declaration retains watermark-only generic behavior, without new inbox controls. Profile 1 cannot represent the new overrides and file partition. Older watermark-only clients preserve unknown override fields; they cannot clear an override just by advancing their watermark. A profile-2 verification/network error never falls back to typed behavior. Production accepts the exact profile-2 read against storage 2 or the additive storage 3; any other identity holds.

A file card takes its personal state like a task, thread or document, with one difference: its activity token is the file's own current `row_version` from the ordinary file record (never a source activity sum), so a new revision resurfaces the card and comment-only activity does not. The source projection only authorizes and locates it, is not required to list files, and the actor-private `file_resource_view_states` row supplies the flags. A private cursor written earlier under a larger projection token keeps its data and hides the card until the file passes that number; no migration or history is kept. The same CAS, durable exact-byte retry and unknown-digest holds apply. A file the viewer cannot read is not shown, and private state never grants source access; a queued file action is held (exact bytes retained) while the file is unavailable or access-removed.

Resurfacing follows the source activity token Tower supplies for the file. There is no client-side source history, snapshot capture or comment-count approximation: a client cannot promise to count retained or deleted comment history beyond what the existing source projection reports.

## Validation boundaries

Frozen `inbox-commands.v1.json` and `inbox-joins.v1.json` are copied byte-for-byte from sol and pinned by SHA256. Local queue/transport tests cover uncertain retries, imported-row insertion races, independent token conflicts, CAS rebases, no-op writes and unchanged-watermark override clearing. Source-join tests cover scope/time boundaries and neutral missing/unauthorized sources.

Sample-Tower device tests and Robolectric Home/Deck controls are synthetic UI evidence. They do not prove an authenticated generic inbox, real two-device persistence, acceptance of the activated backend or public delivery. Candidate builds remain local until manager acceptance, actual-client checks and the AP Vault/Zapstore delivery gates are lifted.

Android Deck already provides the purple floating new-thread action and the same `DeckNewThread`/`ConnectedChat`
composer used by Chats. The destination picker excludes removed-access scopes and channels. Cancellation retains
the channel draft and Deck context; a successful send opens its exact returned thread on Deck's navigation stack.
