# Sidebar navigation

The sidebar belongs to the selected account, Tower and workspace. Home, Inbox, Goals, Reminders, Routines and Apps stay fixed
above Solo. Routines retains the existing `loops` route and remains a preview; this label change schedules no work.
The phone drawer shows Agents after Apps by default. Tablets already list Agents in the section list above these shortcuts. Both open the same Agents screen, including your own agents across machines for eligible signed-in accounts. Settings › Navigation › Agents hides both the left navigation entry and the strip button. An upgrade preserves an explicit off choice.

On short screens or at large text sizes, the shortcuts use a compact two-column layout with text-first shortcuts and reduced Solo padding. Their full labels remain available to
accessibility services. Navigation rows have at least 48 dp touch targets.

Solo has three independent rows:

- The configured Chief of Staff label opens Deck for the viewer's existing two-party channel with that exact assigned agent. Cached assignment and channel metadata route immediately, including offline; missing metadata is discovered through the scoped sync engine. No agent is inferred from a display name, and no replacement channel is created. Ambiguous matches and unavailable targets show an error. An unassigned Chief of Staff row is disabled. Topics retains its explicit Message action.
- Note to self opens Deck for the existing private singleton-viewer DM, resolved by exact participant identity in
  the current workspace partition. Cached metadata opens immediately, including offline. Missing navigation metadata
  is discovered read-only through the scoped sync engine; absent or ambiguous channels show an error. A navigation tap
  never creates a replacement or matches by display name. Account/workspace changes invalidate delayed navigation.
- Topics opens the existing native Chief of Staff topic/status screen. Its existing owner/assigned-agent access,
  unavailable, unassigned and setup states still apply; a shortcut grants no permissions.

Only the scope/channel and DM lists scroll. When there is unread or attention activity, Unread & Active appears
above the Scopes heading. It lists each qualifying channel or DM once in sidebar order, using the current
workspace’s unread preferences. DM shortcuts use the same peer labels and destinations as All DMs.
Marking a conversation read removes its shortcut when no attention remains. Scopes start collapsed. One scope can be open at a time, including none, and new scopes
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

The fixed workspace footer first lists every enabled workspace by name, marks the current workspace and focuses another
with one tap. Same-named workspaces show their NStack host, and every action uses the full boundary ID. Unavailable
workspaces remain labelled and cannot be selected. Choose workspaces and Manage workspace follow the list; the chooser
retains its enable/pause checkboxes, colours and Add NStack connection control. Enabling and focusing are separate:
switching never pauses another runtime or clears its cached content, drafts or queued writes. Navigation reads the selected
partition locally before background refresh. Workspace identity, scopes, channels, context and editor selection publish in one
Compose snapshot after the local reads finish, preventing intermediate navigation from pairing channels with another workspace.
An empty or inaccessible workspace does not inherit the previous one's channels.

Validation includes local SQLite tests for boundary times, metadata edits, revocation and workspace isolation;
Compose tests for fixed/scroll geometry, independent Solo actions, accordion behavior, keyboard activation, and
320 × 480 dp at 200% text; and the corresponding dedicated-emulator checks. These synthetic checks do not establish
live member ACL behavior, actual private topic availability or store-mediated installation.

The Solo assigned-agent shortcut projects the existing local unread/attention channel aggregation onto the exact
viewer–agent DM, using participant identities rather than the channel name. It shows bold text and the standard dot,
including accessibility unread text. Read changes update through SQLite observation while offline. Removed access,
a different assignment or workspace, and ambiguous duplicate DMs do not select another conversation's unread state.
