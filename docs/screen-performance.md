# Screen performance: invalidation, kept state and measurement

## Which changes wake a screen

Store writes report `ChangeKey(table, workspaceId, channelId)`. Message and thread writes name the channel whose rows
changed (a row moving channel names both). A key without a channel means "may affect any channel": tombstones, access
flags and effective-thread membership use it, so deletions, access loss and inherited history reach every screen.

Screens match keys through `ScreenInvalidation` (core), never `{ it.workspaceId == w }`:

- each matcher lists the tables its read touches, and always accepts `ACCESS` and workspace-less keys;
- `conversation(w, channel, shownChannels)` skips other channels' message/thread keys unless a shown row lives there;
  `conversationChannels` supplies the channels of the shown page and, for a thread, of every row of its effective
  transcript (also off the page);
- rows of a conversation get reactions and queued writes from one screen-level read, not a query per row.

When adding a read to a screen, add its tables to the matcher it uses (or a new one) and a case to
`ScreenInvalidationTests`. A missed table is a missed update.

## Hidden sections

Opened sections stay composed behind the one in front (`WorkspaceShell`). Reads of a section root that can be hidden use
`rememberShownQuery`: it reads only while the section is shown, keeps its rows while hidden and reads fresh on return. Rows
are not kept over an access change made while hidden; new keys (workspace, connection, filter) start empty.

## State kept across navigation

`AppModel.screenSnapshots` keeps the last rows of recently left conversations (feed, count, reactions, people) in memory
so a return draws them on its first frame while the fresh read runs. A snapshot is used only for the same open
`LocalStore` instance and boundary, and only if the access revision taken before its read is unchanged. Lock and a
workspace switch clear it and start a new epoch, so a read in flight cannot repopulate it. Parsed Markdown
(`MarkdownCache`) and decoded inline images (`StoredBitmapCache`) follow the same clearing. Reading position
(`chatPositions`), drafts (store) and list search (`SaveableStateProvider`) were already kept.

## Measuring

- `ScreenInvalidationBenchmark` (core, JVM): reads a thread screen's live queries perform during fixed sync bursts,
  for the pre-change matchers and the production ones. Query counts and read time, not device latency.
- `MarkdownParseBenchmark` (core, JVM): parse cost per message shape.
- `PerformanceProbeTest` (device, sample data, `-e perfProbe true`): cached thread opening, channel switching, rich and
  image scrolling (FrameMetrics) and per-keystroke latency with and without a sync burst. Compare builds on the same
  device by alternating them; emulator timings with software rendering are relative only.
- `ConversationReturnStateTest` (device): a returned-to conversation has rows on its first frame and keeps position,
  draft and list search; lock clears kept rows.

## Apps launchers

Apps observes one encrypted personal snapshot and its queued edit in the account catalogue. The row key includes
the canonical origin, signer and library namespace. SQLite invalidations reuse the last decoded snapshot when the
sealed value is unchanged. The active workspace contributes verified launch targets through local queries.
Agent settings do not populate the grid. See [Unified Apps](unified-apps.md) for the migration cases.
Connection/workspace keys and the store instance bound retained rows; access changes invalidate them. Opening Apps
refreshes through existing sync methods without waiting for a network response before displaying cached cards.
File bookmarks and workspace installations keep their existing discovery, native-host caching and authority checks.
Card and management slots share one discovery owner per source; presenting setup controls must not mount a second
copy or continuously publish composable state back to the parent.

`AppsCardsTest` checks narrow/wide wrapping and enabled launch callbacks. `AppsHubFlowTest` exercises the real native
shell against the synthetic Tower, records offline navigation time and captures cards/sidebar through Compose.
`GenericNappletFlowTest` and `NappletRuntimeFlowTest` exercise installed File/workspace apps, cached opening and
updates with post-build identities. These checks do not establish real member access or public-release delivery.
