# Workspace feature flags

Per-workspace flags live where the web keeps them: the workspace's `metadata.feature_flags` object, written by the same
`PATCH /api/v4/flightdeck-pg/workspaces/:id` that saves the workspace profile. A flag is on only when it is exactly `true`.
`core/.../workspaces/WorkspaceFeatureFlags.kt` reads and merges them without dropping other metadata.

| Flag | Default | Effect |
| --- | --- | --- |
| `canvas` | off | Deck's Canvas card (`DeckCard.CANVAS`) exists only while on. Canvas data, routes and the Canvas screen are untouched. |

Admins turn `canvas` on under Manage workspace → Workspace → Edit, with "Show Canvas on Deck"; it is saved with the profile
and applies to every member after their next workspace refresh. When the card goes away, a saved Canvas choice falls back to Inbox.

Goals are hidden from Deck (Hello launcher, Inbox toolbar button) and Home while `GoalsOnDeckAndHome` is false. Goals
screens, routes, tests and data stay in place (Toolbox still lists the Goals app).
