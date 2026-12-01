# Deck inbox, Activity and Home Latest updates

Deck's Inbox and Home's Latest updates are the same cards from one read (`DeckInbox.load`, `DeckActivity.inbox`).

## What they show

- The latest **five days** of activity (`DeckActivity.WINDOW_DAYS`). The boundary is inclusive: a record whose activity time is exactly
  five days before now is shown, one millisecond older is not. A time that cannot be parsed is kept, never silently hidden.
- Deck follows the sidebar's Scope | Channel; Home is workspace-wide. Records of another scope never appear (scope isolation uses the
  record's scope, or its channel's scope when the record has none).
- Newest first, ties broken by id, so the order is stable between reads. No "Needs you / In progress" groups exist until Loops does.
- Each card names its source: `Thread · #channel`, `Channel post · #channel`, `Task · <State> · #channel`, `Document · #channel`,
  `File · #channel`. A channel this person cannot name shows `Unavailable channel`, never an id or private text (`DeckActivity.sourceLabel`).
  The second line says what changed (`DeckActivity.updateLine`: latest words for a conversation, otherwise the reason it is here).

## Activity

The Activity card (after Inbox in Deck) is the full history: the same cards without the window, 50 at a time ("Load older activity"). It
ignores dismissal and has no Done control. Sample data is dated October 2026, so in sample mode the window counts back from
`SampleClock.NOW_MILLIS`.

## Done and Mark unread (personal inbox state)

Done dismisses a card for **this viewer only**. It never completes, archives or deletes the record, never touches another person's inbox,
chat or channel unread badges, Activity or notifications, and never moves the monotonic viewed cursor. The state lives on Tower's existing
actor-private resource view-state row (capability `pg_resource_inbox_state`, additive fields `inbox_version`,
`inbox_dismissed_activity_version`, `inbox_unread_activity_version`, `inbox_dismissed`); nothing is kept on the device alone.

- Controls appear only when a view-state row carries `inbox_version`. An older Tower has no controls. Files have no view state, so no Done.
- Done: `PUT /resource-view-states/:type/:id/inbox` with `expected_inbox_version` and `dismissed_activity_version` = the activity version the
  card showed. Undo (6 seconds) sends an explicit `null`. Mark unread sends `unread: true` alone, which also clears the dismissal. Mark read stays the
  ordinary viewed write and ends a "marked unread".
- A card is hidden while `inbox_dismissed` holds **and** its activity version is not newer than the dismissed-through version, so any new activity
  brings it back. Dismissed cards of the five-day window are listed under "Dismissed", where Mark unread restores them.
- The change shows at once (the local row's version moves on by one and is marked local). Tower's reply or a newer state replaces it; a stale
  version (409 `inbox_version_conflict`) adopts Tower's current state without a blind retry; any other refusal drops the change and reverts it.
- Home and Deck read the same rows, so they agree, and the state survives reload because Tower holds it.

## Tests

`core`: `DeckActivityTests` (window boundary, scope isolation, order, labels, dismissed flag), `InboxStateTest` (store rules, write path, conflict,
revert, contract parsing). `app`: `DeckInboxDismissalTest` (Done, Dismissed, Undo, Mark unread, resurfacing, older Tower). Device:
`DeckInboxStateTest` runs the real sync path against the sample Tower (which serves the same contract) on Deck and Home.
