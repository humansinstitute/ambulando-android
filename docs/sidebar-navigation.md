# Sidebar navigation

The sidebar belongs to the selected account, Tower and workspace. Home, Goals, Reminders and Routines stay fixed
above Solo. Routines retains the existing `loops` route and remains a preview; this label change schedules no work.
On short screens or at large text sizes, the four shortcuts use two columns. Their full labels remain available to
accessibility services. Navigation rows have at least 48 dp touch targets.

Solo has three independent rows:

- The configured Chief of Staff label opens Deck for the viewer's existing two-party channel with that exact assigned agent. Cached assignment and channel metadata route immediately, including offline; missing metadata is discovered through the scoped sync engine. No agent is inferred from a display name, and no replacement channel is created. Ambiguous matches and unavailable targets show an error. An unassigned Chief of Staff row is disabled. Topics retains its explicit Message action.
- Note to self opens Chat in the existing private singleton-viewer DM. Complete authorized discovery verifies the signed-in
  human and the exact participants. If none exists, one can be created through the existing DM contract. Duplicate
  clicks are refused while opening. A lost create reply triggers read-only discovery; unresolved creation is retained
  across relock/restart and never blindly posted again. Ambiguous results, missing DM scopes and denied access remain
  errors. No wiki content is moved or replaced.
- Topics opens the existing native Chief of Staff topic/status screen. Its existing owner/assigned-agent access,
  unavailable, unassigned and setup states still apply; a shortcut grants no permissions.

Only the scope/channel and DM lists scroll. Unread/attention channels appear above the scope directory, using the
existing unread preferences. Scopes start collapsed. One scope can be open at a time, including none, and new scopes
stay collapsed on sync. The separate All DMs directory is unaffected by scope toggles. Its state and list scroll
position reset across account/Tower/workspace boundaries.

Recent DMs use the newest accessible, nondeleted message's creation timestamp, newest first, including activity
exactly 72 hours old. Opening, viewing, renaming or pinning a channel does not count. Timestamps with different UTC
offsets are compared as instants. Unknown and future timestamps do not qualify. The group expires as time passes
without requiring another sync. It contains each channel once; All DMs intentionally includes every authorized DM,
including recent ones.

Recency is a projection of messages already synced to this device. Offline or incomplete history can omit a remotely
active DM from Recent; it remains reachable in All DMs. No sidebar-specific remote history fetch or platform contract
was added. Access revocation removes the channel from these lists without deleting retained data.

The fixed workspace footer opens the existing workspace chooser. Its Open workspace action switches the selected
workspace without pausing other enabled workspaces. Checkboxes continue to control syncing independently.

Validation includes local SQLite tests for boundary times, metadata edits, revocation and workspace isolation;
Compose tests for fixed/scroll geometry, independent Solo actions, accordion behavior, keyboard activation, and
320 × 480 dp at 200% text; and the corresponding dedicated-emulator checks. These synthetic checks do not establish
live member ACL behavior, actual private topic availability or store-mediated installation.
