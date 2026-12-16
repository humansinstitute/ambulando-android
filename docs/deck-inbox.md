# Unified Deck, Activity and Personal Inbox Controls

Workspace Deck (`WorkContext.HOME`) and Channel Deck (`WorkContext(scopeId, channelId)`) share one activity projection (`DeckInbox.load`, `DeckActivity.inbox`) and one flat list layout with hairline dividers and day headings (`Today`, `Yesterday`, weekday, date). Both Decks support `All`, `Unread` and `Mine` shortcuts, a `Show` (Threads, Tasks, Docs, Files with live counts) and `From` (`Last 5 days` / `All activity`) filter dropdown, and inline search. The latest five days are inclusive, newest first with stable ID ties; future and unreadable timestamps are excluded from the bounded feed. Switching `From` to `All activity` retains full history and ignores personal dismissal.

Workspace Deck shows a time-appropriate greeting and date, the collapsible private Daily Briefing (`Only you`, excluded from Channel Deck), Goals (with checkpoint dots, readable progress, target/overdue dates and focus ordering), workspace Pinned items, and In progress work (only actual `in_progress` tasks, bounded to the latest 5 ordered by most recent meaningful activity, independent of the 5-day feed window, using active agent status as metadata only, and linking via **View all** directly to the Kanban board). Channel Deck omits the greeting, briefing and goals, focusing on channel search, filters, **New thread**, channel pins (**Pinned here**), and the channel's latest 5 In progress tasks with **View all** opening the channel Kanban board. On wide screens (`>= 840 dp`) Deck uses a 68/32 two-column layout; on phones the supporting sections appear as compact live-count controls opening bottom sheets. Quiet channels with no five-day activity offer older activity and starting a new thread.

## Personal controls

Unified Deck rows expose touch- and keyboard-accessible quick actions (Done with this update, Pin/Unpin, Mark unread, and when applicable Mark read, Complete task, Open thread or Delete message) via the trailing `⋯` control, long-press, and TalkBack custom actions, while legacy card rows (`DeckInboxRow`) retain direct 48 dp horizontal controls. **Done with this update** (personal inbox dismissal) stays explicitly distinct from **Complete task** (shared task state). Each action keeps a 48 dp minimum target and clear accessibility label.

On a Channel Deck chat, single and bulk Done mark the chat read and dismiss it through the activity version shown. The typed inbox PUT includes `unread=false` and matching viewed and dismissed positions. Generic App Data applies the same changes in one row mutation. Both preserve later replies and any newer manual unread marker. Undo restores the card and leaves the read position in place.

Single chat Done commits the local update and its queue entry together. Bulk Done keeps unconfirmed rows available for retry and checks both positions against the original activity. Bulk Done completes selected tasks through the task state queue. Other personal dismissals leave read positions unchanged. Mark unread restores the card and sets a versioned override. A view clears a covered override even if the read position stays unchanged.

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

## Cross-device catch-up on resume

Another device's read or Mark unread normally arrives as a live `resource_view_state` hint. A hint can be missed (for example, a backend path that saves the row without emitting the event, or a stream closed while Android is in the background), so every foreground start, unlock and network return also re-reads each enabled workspace's view-state snapshot (`WorkspaceRuntime.catchUpInboxAfterResume` → `WorkspaceSync.catchUpInboxAfterResume`). The workspace in view is read first at visible priority, others in the background.

- The read uses the existing inbox job key and bypasses only that key's failure backoff, so an offline spell earlier cannot leave the inbox stale for minutes after the network returns.
- Signals that arrive together (the foreground start and the network callback that follows it) share one read within `INBOX_RESUME_SPACING_MILLIS`. A failed read is never suppressed.
- The store keeps a higher local read position and any unconfirmed local inbox change (`inbox_local`, CAS `inbox_version`), so an older snapshot cannot undo a pending read or Mark unread.
- Offline, the read fails without touching cached state; nothing is read for a paused, unvalidated or access-removed runtime, or while the identity cannot read. Rendering never waits for it.

`InboxResumeCatchUpTest` covers the stale backoff, both directions of another device's change, pending local read and Mark unread, offline and reconnect, spacing, access loss and a locked identity. It is synthetic transport evidence, not a two-device check against a live backend.

## Validation boundaries

Frozen `inbox-commands.v1.json` and `inbox-joins.v1.json` are copied byte-for-byte from sol and pinned by SHA256. Local queue/transport tests cover uncertain retries, imported-row insertion races, independent token conflicts, CAS rebases, no-op writes and unchanged-watermark override clearing. Source-join tests cover scope/time boundaries and neutral missing/unauthorized sources.

Sample-Tower device tests and Robolectric Home/Deck controls are synthetic UI evidence. They do not prove an authenticated generic inbox, real two-device persistence, acceptance of the activated backend or public delivery. Candidate builds remain local until manager acceptance, actual-client checks and the AP Vault/Zapstore delivery gates are lifted.

Android Deck already provides the purple floating new-thread action and the same `DeckNewThread`/`ConnectedChat`
composer used by Chats. The destination picker excludes removed-access scopes and channels. Cancellation retains
the channel draft and Deck context; a successful send opens its exact returned thread on Deck's navigation stack.
