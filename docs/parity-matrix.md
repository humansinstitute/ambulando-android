# Native feature status

The reference is the current native iPhone client, including its later local document-editor changes, rather than the
full web application. This matrix distinguishes implementation from verification. It is a review checklist, not a claim
that an emulator is an authenticated live member session.

| Area | Android implementation | Evidence / qualification |
| --- | --- | --- |
| Quick Data | Current channel HTML Files use one document port for shared values and contributor responses. The host checks the File, current revision, actor and standard workspace before sending online commands. Settings offers separate owner approvals for v11 and v12. Storage v12 enables revision history for shared values and responses only. | Requires verified read profile 11 on reviewed storage 11 or 12. Routines keeps read profile 10. No offline save or temporary substitute. Live cross-client and two-contributor verification remains pending. |
| AI Usage & Billing | Settings reads the unlocked personal ledger on demand. Spend by UTC day or month, agent and model comes from all settled calls. History pages contain signed changes to credit. Refresh replaces the snapshot. Leaving the screen discards it. | Signed request and owner checks in core, Compose fixtures for switching accounts, failures, refresh and pagination. Requires the managed AI usage route and a network connection. |
| Identity/PIN/Keystore | Import, trusted-session resume, unlock/lock, unavailable-vault retention, explicit removal | Core and dedicated-device identity tests |
| HTTPS/Tower | Descriptor, exact-body NIP-98, workspace app binding, redirects refused; bundled/shared peer-scoped FIPS HTTP/SSE | Core transport tests; broker-read live scopes/channels/task parsed by Kotlin |
| Shared navigation | Workspace/scope/channel, DM labels, sidebar/order/collapse, independent section stacks, view lock. The open section and each section's record stack (including open conversations) are saved per connection and workspace and restored after Android ends the process; the sidebar's scopes and channels are re-read every minute while the app is in front, even when the event stream looks healthy | Synthetic app workflow retains channel across navigation and Activity recreation; `RouteStateTest` (save/restore every stack, other-workspace routes never restored, damaged state restores nothing); the 60-second reconcile is source-reviewed, not separately timed on a device |
| Chat | One Messages list with per-thread reply summaries opening threads; opens at newest with near-bottom follow and per-conversation reading position; drafts, durable signed outbox, retry/discard, reactions (the web's seven, sent by Tower wire name; earlier builds sent the emoji character, which Tower's schema does not accept), signed edit that keeps structured mentions and offers the `@` lookahead, delete; a bare `@` lists the people and agents you tagged most recently first | Synthetic send/recreation; core interrupted-send/idempotency and access-removal tests; Robolectric first-layout visibility, follow and restore tests |
| Thread/message menus | Header beside Pin/Close: Rename thread (online `PATCH /threads/:t` with the stored `row_version`; a stale version is refreshed once and retried only if the title is still the one being edited, otherwise the other change is reported), Copy message, Copy reference (canonical root message), Get it done, latest-session Autopilot Link and author-only confirmed Delete. Per-message menus share the actions and offer Branch from here through the existing typed Tower route, retaining the inherited agent for unaddressed replies. Ready-task output/assignee/instructions/excerpt/source metadata use the durable write queue. Sending returns to newest even from older history | Root lookup is independent of the visible message page; missing/deleted sources never substitute replies. HTTPS session links use workspace metadata or the sending agent's own launcher. Android threads occupy a full section, so no modal zoom control is needed. Core MessageFlowsTests, app follow/restore tests and synthetic ThreadMenuFlowTest; no authenticated member validation |
| Mentions | Inline `@` lookahead publishes local rows before network File/Goals enrichment in chat, task comments and document comments; stale queries/boundaries cancel immediately. Over the local store: people/agents, documents, tasks, chat threads (the web's canonical `chat:<channelId>#<rootMessageId>` token), channels, scopes, with type prefixes; web tokens, composer pills, structured `mentions` for people/agents only; trigram FTS5 title index (schema 6) | Core lookahead/index tests including a 25,000-record timing bound; flows and opportunities are not stored on Android and are not offered |
| Attachments | SAF and clipboard URI uploads, resumable placeholders inserted at the caret (editable, positionable `![name](storage://…)`), stripped image metadata, cached inline images with a full-screen zoomable overlay, standalone attachments only when not inline, share from the overlay | Photo privacy/device tests; upload coordinator implementation; end-to-end platform variations need field testing |
| Chat composer | Keyboard image MIME/commitContent, clipboard/context-menu and explicit Paste; inline message editing with mentions, durable canonical updates and reply-draft restoration; per-conversation local ordering with remote artefact preparation outside it, press-time Send snapshots (durable draft revision) that keep later text/attachments, cancellable artefact Send ([details](chat-composer.md)) | Dedicated-emulator synthetic-backend input/edit regressions; `ComposerIsolationTest` (held preparation vs other chat/workspace, same-chat newer text, attachments, failure, cancel) and emulator `ArtefactSendResponsivenessTest`; live member acceptance remains separate. Mac/iPhone/web parity tracked on the responsiveness tasks |
| Text attachments | Automatic exact UTF-8 paste files, retained composer selection, numbered names/Undo, bounded draft/sent editors, original/version history, offline cache and durable edit recovery | Core boundary, byte preservation, commit failure, context isolation, retry/rename and conflict tests; synthetic emulator paste/recreation/send/edit/history/conflict flow and multi-megabyte log/Unicode paging. Large clipboard copies use Download instead; authenticated member use remains for field review |
| Tasks | Native list/board, create, state/priority/assignee (avatar-backed searchable selection with explicit Save/Cancel), edit/comments, pending writes and conflicts. Task detail shows the parent (labelled unavailable rather than guessed), direct subtasks with status (archived included, dependency successors excluded), descendants that expand in place with cycle protection, a count whose `+` marks an unconfirmed list, relationship completeness (complete, partial, restricted, offline) and Add subtask through the durable create queue with the parent's channel fixed. Comment fields offer the `@` lookahead and send structured actor mentions | `TaskHierarchyTest`, `CommentMentionWriteTest`, `CommentAuthorTest`; synthetic emulator flow adds a subtask and opens it. Each parent's confirmed child membership, completeness, restriction and refresh state are stored (`task_relationships`, schema 7): a complete paged read replaces membership without deleting or re-parenting task records, authorized upserts, write acknowledgements and tombstones update it in the same transaction independent of clock skew, completeness-only changes are observed, and unloaded/cached/partial/offline/restricted lists carry an uncertain `+` count, including a once-complete list whose refresh failed, stopped at its page budget or was interrupted by relaunch (its last confirmed children stay, removed members do not return). `TaskRelationshipStoreTests`, `TaskHierarchyStatesTest`, `TaskHierarchyFlowTest` (synthetic emulator) |
| Documents | Native rich reader; same bundled Tiptap editor/preservation code; leases, formatting, uploads. Default opening mode (View, or Edit from Settings, once per visit). Comments show author photo/name/time, replies, quoted selections and resolve/reopen; comment on selected text. **Preserved drafts and reconciliation** (see [document-reconciliation.md](document-reconciliation.md)): durable per-workspace drafts that survive offline, relaunch, lock, an expired lease and lost access; a persistent Newer version available notice and Review changes (line diff, copy, Accept latest with confirmation and preservation, Merge my changes over a verified retained common base with per-overlap Use local/Use latest, edited preview, Reconcile preview with latest, Edit merged result as a local draft that only Save publishes); claimed-draft saves with latest-head preflight, lost-answer acknowledgement and upload receipts. **Authority**: per-session leases, `document_concurrent_edit_v1` only when advertised (never downgraded), explicit confirmed takeover of the inspected lease (across people; Tower authorizes) after preserving local work as a recovery, saved-version chooser. **Wiki** (see [wiki-links.md](wiki-links.md)): stable links open by id, title-only links resolve/choose/create, `[[` panel and Link picker (this channel first, every scope on request), create-and-link as one durable write that links the source before it is retired, Linked from, Move | Core: merge/journal/saver/controller/wiki/write-hook tests incl. Unicode and rich envelopes, concurrent and disjoint and conflicting edits, stale versions, retry/lost answer, offline/relaunch, ambiguous and deleted links, workspace separation; Tower stand-in tests of the production save adapter; Robolectric screen tests; bun tests of the page bridge; synthetic-emulator flows (`DocumentReconciliationFlowTest`). A connected test types into the real editor page with key events. Not exercised against a live Tower or a second real editor; Tower must serve the capability markers for concurrent editing |
| Private NSites | `.nsite` Files (any recorded type) and legacy ZIP packages install after strict verification and explicit trust; first consent opens the app and adds a workspace + File App card shown by alias. Card and `https://<alias>/` launch verified local bytes offline; Options: source File, update, details, permissions, uninstall. Targeted background freshness check, staged update through viewer load, high-water rollback/substitution refusal, alias collision refusal, revocation and encrypted-workspace fail-closed. See [private-nsites.md](private-nsites.md) | Core policy/package tests, app listing/archive tests and synthetic-emulator `PrivateFileInstallTest` and `PrivateSiteLifecycleTest`; Mac/iPhone parity tracked on the NSite parent task; no authenticated live member check |
| Files | Context lists/folders, upload, hash-verified download, explicit document-picker save, image/text preview, external viewer/share | Core storage/integrity tests; FileProvider scoped to download cache; platform chooser paths need field testing |
| Deck/search/pins | Channel Inbox overflow opens the current available channel’s existing settings, with task, document and chat actions plus Mark all as read for all four resource types. The latter uses synced personal positions across pages and filters, scoped to the channel on Deck and the workspace on All Activity (workspace/all-channel/unavailable contexts omit Channel options); native card pager, activity filters/read state, pins, canvases/recent/launchers; local FTS. Search groups results as Tasks, Documents, Files and Messages, debounces typing, says where each result lives (scope · #channel) and opens file results. Deck's New thread (floating + and Inbox +) opens its own composer over Deck, preselecting the context's channel or asking, using the channel's own composer (paste, mentions, attachments, drafts, IME) and opening the thread Tower creates for exactly that send; on a window of 760dp or more the sections and context stay in a permanent sidebar | Core projection/store tests and synthetic inbox; synthetic emulator search flow; broad card/action UI regression coverage remains limited |
| Sync | Bounded/coalesced scheduler, reserved user work, foreground resumable events, opt-in WorkManager reads, durable outbox/writes | Core scheduler/store tests; synthetic send workflow; cold-process WorkManager transfer recovery is implemented but not physically power-loss tested |
| Profiles | Verified kind-0 relay names, avatars and bios, separate credential-free cache and opt-out | Core profile policy/signature tests and avatar device tests |
| Local-agent companion | Agents includes visible installations and agent-kind workspace members. Current kind-0 names and avatars decorate the enrolled identity; avatar cards show its public bio. Chat mentions send to the same key through the signed outbox. Status follows reported activity. Settings and owned-agent details can check the unlocked owner’s available Managed Tinfoil credit on demand. The personal ledger reports account admission only. Only a compatible v2 host reports agent spending permission and accepts explicit changes. Creation and execution stay on Mac. | Profile store and card, mention search, signed message and managed credit JVM checks. Mac helper enrolment and provider setup require the Mac. |
| Daily Metrics Apps | Default Apps entry, explicit empty setup, metadata-based private tracker adoption and multiple-instance chooser; direct existing File host without source/history chrome. Relative and selected-origin in-app links; no new OS domain association or shared web placement preferences | Synthetic discovery/routing and dedicated-emulator persistence/lifecycle validation; live member verification remains separate |
| Channel artefacts | Artefacts combines Docs and rich Files with title/type filters, channel creation, private File pins and direct chat/pin/File opening; shared Excalidraw editor, HTML sandbox, explicitly trusted daily-tracker File host with self-DM JSON/CAS storage, historical browsing/source restoration and durable source drafts with stale-save protection; an unsaved whiteboard draft is shown read-only while its original base is verified. See [channel-artefacts.md](channel-artefacts.md) | Focused transport tests and synthetic dedicated-emulator navigation/create/edit/version flows; authenticated live member and cross-client checks remain separate integration evidence |
| Canvas | Full-screen canvas with bottom exit/fit/edit bar (global bars hidden, inset- and keyboard-aware); native pan/zoom, live native naplets; create/rename; typed searchable add dialog including Create board; naplets: drag to move/resize, open, duplicate, reorder, exact frame, remove; drawings: create text, rectangles, ellipses, diamonds, arrows, lines and frames (tap or drag), edit text and text size, move/resize, drag arrow ends (bends kept), line style and arrowheads, duplicate, reorder, delete, and group selected items in a group frame (ungroup by removing it) | Core scene/edit/element/geometry and board-creation tests against a fake and the sample Tower; synthetic emulator flow draws, edits, duplicates, reshapes and groups. Freehand drawing, undo/redo and multi-item move are not offered on Android; broad canvas regression coverage remains limited |
| Task tree/boards | Native relationship graph and create child/successor; native board previews and bundled Excalidraw editing/versions | Core graph/board tests and editor-host/device rendering tests; full multi-device conflict exercise remains a field-test item |
| Context/agents/Toolbox | Native tree/references, agents/activity and HTTPS launchers | Core parsers/policies, synthetic records; WApp and personal-agent configuration stays in the web app |
| Browser files | Android file/capture/folder pickers; streaming HTTPS and generated exports; document-scoped cancellation, origin-bound dialogs, fullscreen, per-page permissions and safe GET-tab restoration | See [browser file flows](browser-files.md) for support, security boundaries and remaining limits |
| Browser/NIP-07/HTML | Isolated browser/editor/artefact profiles; native consent for signing and NIP-44 v2 self/peer encryption; no-network HTML; renderer-exit recovery | Device bridge/sandbox tests and core consent/policy tests; unsupported WebViews fail closed |
| Management | Manage Workspace ([workspace-administration.md](workspace-administration.md)): workspace profile/avatar/delete, scope and channel create/rename/prompt/order/archive, channel creation with explicit atomic grants, scope setup with the product template, members, groups with nesting and atomic enrolment, channel grants, scope roles under the edit lease and revision, app delegations, installation reconcile/revoke, managed-app activation, publishing grants and key rotation. Online and confirmed only. Each write re-reads `/me`; non-administrators are allowed only by the exact resource authority just read (a grant naming `channel.grants.manage`, the scope's `can_manage`, a delegation naming that installation). Unknown, restricted, unsupported and offline states are named; cached lists are never authority | Core `AdministrationTests`, `ScopeSetupTests`, `AvatarUploadTests`, Robolectric `AdministrationUiTest`, emulator `AdministrationFlowTest`; the synthetic Tower is not Tower. Group and grant response shapes follow the iPhone/web contract and were not exercised against a live Tower |
| Notifications | Shared Tower inbox (`org.wingman.notification.item` v1): bell with unread badge, list with Inbox/Unread/Archived and category filters, read/unread, dismiss (with a six-second Undo), archive, mark-all-read bounded to what was seen, tap routing to thread/task/doc/channel with a generic card for unknown kinds, redacted "no longer available" items, per-app view (`client_app_id`, shared read state, `rules_revision` reset), per-category inbox settings written by per-key compare-and-set on the app-specific rule, honest empty/unsupported/access-lost states, offline reading, durable CAS writes | Core model/store/replay/CAS/recovery tests against a stubbed Tower and a contract-following sample stand-in; Robolectric screen tests. Not exercised against a live activated Tower in this build. FCM permission/channel/registration/tap path implemented; provider/device delivery requires actual Firebase client and Tower configuration. See android-push-setup.md. Quiet hours are not offered |
| Access loss | Keep previously received content read-only, stop queued fetches/mutations; true tombstones delete | Core store and new retained-document/unsent-message integration tests; intentional difference from iPhone purge behavior |

## Unsupported on Android

Feed, direct Autopilot pipeline/session views, workrooms. Not offered on any native client (no supported contract): group rename/delete, removing or promoting a workspace member, managed-app uninstall/runtime teardown. Web-owned
WApp and personal-agent configuration is not recreated. The app does not promise indefinite background execution.

Android OS push uses Firebase Messaging with canonical Tower registration, actual Firebase Android config and OS
permission. No second app or background GET credential is required for generic locked/cold presentation. No real
provider/device delivery is claimed by source or simulated tests. See [setup and acceptance](android-push-setup.md).
Existing offline inbox/CAS behavior remains.

Thread archive has no confirmed Tower route (iPhone does not offer it either). Branch creation and inherited-agent reply metadata are covered by synthetic typed-route tests. Effective transcript membership, read-only inherited rows, nested branch selection and history beyond 500 rows are implemented; see [branch history](branch-history.md). Live member branch history remains for review. These are remaining differences, not claims of complete web-feature parity.

## Parity audit against the current iPhone/Mac apps (iPhone build 61 / Mac build 52)

Reference: the Swift apps and the web client at the dates in the release notes. Each workflow was compared by source
inspection on both sides; "Evidence" names the tests or files, and the validation section says what kind of run each is.

| Area | Status on Android | Evidence / reason |
| --- | --- | --- |
| Navigation and context | Parity for workspace/scope/channel, DM labels, section stacks, restore after process end, now **per enabled workspace** (see the multi-workspace row) | `RouteStateTest`, shell tests, `MultiWorkspaceRuntimeTests`, `MultiWorkspaceFlowTest` |
| Multiple workspaces and Towers | Parity with the iPhone/Mac runtime design ([multi-workspace-storage.md](multi-workspace-storage.md)): several workspaces on one or more Towers enabled at once, each with its own partition and runtime behind one bounded fair scheduler; chooser grouped by Tower with enable/pause, colour, order, collapse and Add Tower with the same unlocked identity; shared Unread & Active rows keep their source workspace; "Working in" composer indicator and faint header tint; per-workspace navigation, drafts, outbox and cursors persisted; empty selection is explicit; pause/resume with revalidation before any send; boundary guard on every runtime request; disconnect retires one Tower's partitions; background windows rotate between enabled workspaces. Intentional differences: access loss keeps received content read-only (write gate closed, pending work kept) instead of purging; presigned transfers started before a pause may finish in the system (bytes only); the optional locked read credential covers only its pinned Tower; no combined Home dashboard (also absent on iPhone/Mac) | Core: `WorkspaceStorePoolTests` (unique import, identical ids on two Towers, ambiguity withheld, idempotent and interrupted imports, retire/reconnect), `ScopedSchedulerTests` (namespaces, pause isolation, stale answers after pause, rotation, per-Tower occupancy), `MultiWorkspaceRuntimeTests` (two synthetic Towers with identical workspace ids: separate stores and writes, pause/offline/queued sends, revalidation gate, access loss and regain, disconnect, boundary guard), `WorkspaceCatalogTests`; emulator `MultiWorkspaceFlowTest` (synthetic Towers only). Not exercised: a live Tower, a physical phone, background windows granted by Android, real accounts |
| Account / NStack persistence | Parity for descriptor, identity vault, trusted session, removal, reconnect | Core identity/store tests; unchanged this build |
| Chat, threads, Markdown, media, mentions | Parity, including the full reaction set, edit with mentions, rename, branch, Get it done, tables and inline media. Not offered: thread archive (no confirmed route) | `ReactionEmojiTest`, `MentionTest`, `MessageFlowsTests`, synthetic emulator flow |
| Tasks | Parity for list/board/detail/comments and subtask hierarchy. Per-parent membership table persisted as on iPhone | `TaskHierarchyTest` |
| Documents | Parity with iPhone/Mac build 64 / Mac 55 for preserved drafts, three-way review/merge, concurrent-protocol negotiation, explicit takeover, saved versions, the `[[` picker and create-and-link. Intentional differences: the minute checkpoint runs only while the editor is in front (Android may end a backgrounded process; local drafts are written on every edit and on stop); Save keeps the editor open, as on iPhone; the editor toolbar scrolls horizontally | Core, Robolectric and synthetic-emulator tests (see above). The take-over, concurrent and recovery paths follow `document_edit_session_v1` / `document_concurrent_edit_v1` and need live Tower validation; they were exercised against an in-process stand-in only |
| Files, versions, text attachments | Parity for folders (read), upload, download, preview, share, text attachments with history. No folder create/move or file rename/delete (iPhone has none either) | Core storage/text attachment tests |
| Inbox and notifications | Parity for the shared inbox, filters, CAS actions and Undo. FCM OS path; live delivery configuration-gated | `NotificationsScreenTest`, core notification tests |
| Canvas, naplets, boards | Parity for create/rename, live naplets, drawing edit, boards with versions. Android adds drawing edits iPhone does not have; no freehand, undo/redo or multi-item move | Core canvas tests, synthetic emulator canvas flow |
| Permissions | Parity for the administration workflows the iPhone offers (members, groups and nesting, channel and scope access, delegations, installations, activation, publishing, workspace profile/avatar/delete, scope setup, channel creation with grants). Authority is re-read before every write and decided on the exact resource; every write is still decided by Tower. Not mirrored: a delegation is created for one app and one destination (other filter combinations are shown, not authored); the group directory is administrator-only so a non-administrator's group-derived channel authority is unprovable and treated as absent | `AdministrationTests`, `AdministrationUiTest`, `AdministrationFlowTest`; see the administration validation record below |
| Search | Parity: local index, grouped results with location, opens every kind | Synthetic emulator search flow |
| Pins and order | Parity, including versioned relative ordering and hold-to-drag | Existing pin-order tests |
| Offline and outbox | Parity: durable signed outbox and write queue, retry/discard, idempotent resend, resume after unlock | Core outbox/write tests |
| Background sync and resume | Parity for foreground stream, catch-up, WorkManager reads, network-return refresh; periodic structure reconcile added. Paginated event polls coalesce inbox hints into one complete snapshot; normal poll cursors wait for that snapshot, while gap recovery retains its retrying full catch-up. FCM generic OS delivery independent of background reads; provider/device validation pending | Core scheduler tests; `EventInboxCatchUpTest` exercises real polling, parsing and SQLite: three event pages with a 23-page synthetic inbox require 23 rather than 69 inbox requests. Failure/retry, cancellation, other-record updates, no-hint progress and gap recovery are covered. Request-count evidence is not phone navigation timing |
| Migrated read-position cost | Single-resource and small read marks query the actor-scoped natural key, retaining imported row IDs and CAS/monotonic updates; conflict retries use the same bounded lookup. Larger bulk marks retain the paginated snapshot and atomic-batch budget | `GenericPersonalWritesTest`: 4,121 own rows plus another actor's row; a single mark uses 1 query instead of 21, one conflict uses 2 instead of 42, and its local acknowledgement reads 1 row instead of 4,121. Bulk 100/500-resource marks retain 21 queries, or 42 with one conflict; refused/revoked and duplicate natural-key replies cannot write. `AppDataReadsTest` measures a complete inbox refresh at 21 generic watermark pages plus 21 typed counter pages for 4,121 resources; both sources remain required for correct unread counters |
| Error and retry states | Parity for send/write/save failures, access loss (Android keeps read-only copies by design), relationship and group refusals explained | Core tests, screen tests |
| Goals | Workspace Home (globe and sidebar Home; Deck stays its own section) shows active goals in the shared focus order: three full cards (name, description, start/progress/target, checkpoint dots), a quieter peek at the fourth and "Show all N goals" inline; reorder by drag, menu or accessibility actions, saved as optional `focus_rank` writes (one expectation-checked edit per goal, stop on first refusal with "Saved n of m order changes"). Daily Briefing reads owner-private saved agent paragraphs from a generic versioned File, with Perth date/history, narrative-only display and explicit unavailable/pending states (see `daily-briefing.md`); Latest shows the five most recent accessible conversations. Goals list/detail: Active/Completed/Archived, name, description, optional date-only start/target, ordered editable checkpoints, linked existing chats/tasks/Docs/Files, complete/reopen/archive/restore. Goal and checkpoint forms: labels above bordered fields, first field focused, Enter moves on / adds a line in descriptions, Tab/Shift-Tab, Esc cancels, Ctrl/Cmd+Enter saves, Save disabled with the reason. App-owned normalized SQL for active native-v1 channels, retaining canonical File UUIDs; unmigrated channels keep `application/vnd.ambulando.goal+json` v1 Files and immutable CAS versions. Workspace Goals combines accessible channels, independently of personal Home; per-channel authority history and namespace outage guards prevent storage downgrades ([storage](goals-relational.md)); unknown fields preserved | Core `GoalFocusTests` (shared `goals/focus-order-v1.json`, same vectors as Mac/JS), `GoalHomeTests`, `GoalsControllerTests` (batch move, stale/archived mid-batch), `LatestChatsTest`; JVM `GoalFormUiTest`, `HomeUiTest`, `HomeRoutingTest`; synthetic-emulator `GoalsFlowTest` and `GoalsHomeFlowTest` (real key events; phone, small phone with large text, wide). **Web and iPhone do not implement Goals yet**. Agent publication uses the broker-signed helper and existing File CAS versions; scheduler/publication review belongs to Rick. Not exercised by an authenticated member session on Android |

## Validation limits

Emulator data and identities are synthetic and stored separately. No real identity was imported into an emulator and
no fixture was sent to a real channel. Broker-authorized host reads verify some live response contracts; the broker's
workspace-wide discovery route is outside this worker's authority. Authenticated live in-app member workflows, real
device vendor WebView differences, multi-device conflicts and OS process/power-loss transfer behavior require field
review. Those are verification limits, not evidence of tested live parity. See the release notes for the exact build.

## Build 13 (0.3.0) validation record

- Source: core JVM suite 533 tests (0 failures, 1 optional live-contract skip), app JVM suite 29, editor suite 11 tests,
  `lintDebug` clean.
- Dedicated Android emulator (API 36, synthetic sample data, no real identity or Tower): the connected suite ran 34 tests;
  33 passed and one (the live HTTPS download check) was skipped because it needs network reachability. The new
  `ParityFlowTest` covers wire-name reactions, edit, thread rename, subtask creation and parent navigation, grouped search,
  default Edit mode (once per visit), document move, and saved-screen restore after a new start. This run also caught and
  fixed two defects before release (a crash saving screen state inside Compose's read-only snapshot, and a comment field
  that expanded to fill its row).
- Update path: the signed 0.2.5 (12) APK was installed on the emulator and the signed 0.3.0 (13) APK installed over it with
  `adb install -r`; the install time stayed the same, the version became 13 and the app started with an empty crash log. No
  authenticated account or physical phone was used, so upgrade retention of a real account's data is not shown by this run.
- Not exercised against a live Tower: group and channel-grant response shapes, thread rename, document move and subtask
  relationship reads were exercised against the in-process sample Tower and fakes only.


## Build 14 (0.4.0) document package validation record

- Source: core JVM 634 tests (0 failures, 1 optional live-contract skip), app JVM 37, editor bun suite 19, `lint` 0 errors.
  Core tests cover merge, journal, saver, controller, wiki and write-hook behaviour with a Tower fake for the exclusive and
  concurrent protocols, lost answers, offline and relaunch; the production save adapter against the sample Tower;
  Robolectric screens. The explicit-Save-only hold of a merged or restored draft is stored in the draft row, with tests for a
  deleted, stale or unreadable review journal, further typing, a failed Save and the return to ordinary autosave.
- Dedicated Android emulator (API 36, synthetic sample data, no real identity or Tower): the full connected suite ran 39
  tests; 38 passed and the live HTTPS download check was skipped (needs network). `DocumentReconciliationFlowTest` covers
  review, merge, Edit merged result and Save, Accept latest with confirmation and preservation, confirmed takeover after
  preserving local work as a recovery, the Link picker with create-and-link, and typing into the real editor page with key
  events, reopening, recreating the activity and saving. Several earlier full runs on a loaded host showed one-off timeouts
  in unrelated UI tests that passed alone and in a later full run; one `ParityFlowTest` failure was test pollution (the
  sample document stays where an earlier run moved it) and is fixed.
- Not exercised: a live Tower, a second real editor, the concurrent protocol on a server that advertises it, a physical
  phone, typing with an IME composition, upgrade retention of a real account's drafts. Several workspaces, administration,
  and push remain outside this package. Task-hierarchy persistence is now in source (not yet in a numbered release); it was not exercised against a live Tower or on a physical phone.

## Build 15 (0.5.0) task hierarchy validation record

- Source: core JVM 654+ tests, app JVM 45, editor bun suite 19, `lint` 0 errors. Independent review of per-parent membership
  found and fixed: a replayed or late relationship page could reopen a finished read in the same generation (pages now name
  the cursor they were fetched from); closing the store freed the native SQLite handle under a running statement (JVM crash,
  now waits behind the in-flight statement); the HELD-relaunch document tests saved before the background lease pass finished.
  Added a schema 6 to 7 upgrade test.
- Dedicated Android emulator (API 36, synthetic data): every connected test class passed run one class at a time (the live
  HTTPS download check is skipped without network). Running all classes in a single instrumentation process on this loaded host
  crashed inside Compose's runtime in unrelated screens, so the classes were run separately.
- Not exercised: a live Tower, a physical phone, real accounts. Several workspaces, administration and push remain open.

## Build 16 (0.5.1) uncertain-count validation record

- Fix: a once-complete subtask list no longer keeps an exact count while its refresh is partial, failed or interrupted
  (core 660 and app 48 JVM tests, zero failures; `lint` 0 errors).
- An earlier stale-cache/skewed-child connected failure was diagnosed as test timing, not a product race: the sample
  workspace's own channel task-list sync is authoritative, so it correctly flagged tasks the test injected into the channel
  (Tower never lists them) when it landed after the injection, and a relationship read begun after an injected child replaced the
  membership. About 2 in 5 reruns failed before, 0 in 15 after the tests waited for task syncs and the screen's own refresh to settle.
- Dedicated emulator, every connected class run separately: all passed except one intermittent `ParityFlowTest` chat-edit
  dialog that did not open in about 1 of 6 reruns (unrelated to tasks; open) and the live HTTPS download check, skipped
  without network. Running all classes in one instrumentation process still crashes in Compose on this loaded host.
- Not exercised: a live Tower, a physical phone, real accounts.


## Multi-workspace runtime validation record (build 17, 0.6.0)

- Source: core 680 JVM tests (0 failures, 1 optional live-contract skip), app 48 JVM, `lint` 0 errors. New core coverage:
  `WorkspaceStorePoolTests` (5: unique legacy import with drafts, outbox bytes and navigation moved once; identical workspace
  ids on two Towers with ambiguous cache withheld; application namespace and origin normalisation; rolled-back and retried
  import with a corrupt backup failing closed; disconnect retiring one Tower and a reconnect starting fresh) and
  `BoardDraftRestoreTests`; `ScopedSchedulerTests` (6: identical keys never coalesce across workspaces, pause isolation and
  stale-answer refusal, rotation, per-Tower occupancy, per-workspace idle); `MultiWorkspaceRuntimeTests` (6, two synthetic
  Towers serving the same workspace ids: separate stores and writes, pause/offline/resume sends once, no send before
  revalidation (mutation-checked), access loss and regain, disconnect/reconnect, boundary guard); `WorkspaceCatalogTests` (2).
- Dedicated Android emulator (API 36, synthetic data, no real identity, Tower or physical phone), every connected class run
  one at a time on the final source: `ConnectedAppTest` 2, `ConnectionSettingsTest` 1, `ParityFlowTest` 6, `NotificationInboxFlowTest` 1,
  `ThreadMenuFlowTest` 1, `TaskHierarchyFlowTest` 3, `DocumentReconciliationFlowTest` 5, `TextAttachmentFlowTest` 1,
  `BatchInteractionTest` 2, `OvernightFeedbackFlowTest` 3, `MultiWorkspaceFlowTest` 4 (stacked sidebar with shared unread and
  workspace switching without stopping the other, send isolation with offline queue/pause/re-enable sent once, a second Tower with
  identical workspace ids added through the chooser, access loss labelled with writes closed), plus browser, web, avatar and
  identity classes (the live HTTPS download check is skipped without network). A separate force-stop run
  (`MultiWorkspaceProcessDeathTest` phase 1, `am force-stop`, phase 2 in a fresh process) confirmed both workspaces still enabled,
  the one in front, each workspace's own section and each workspace's draft restored.
- Upgrade in place on the emulator (debug signer, synthetic data): the previous build (`f1a8b88`, single database) was left with a saved
  draft and an unsent message, this build was installed over it (`install -r`), and `UpgradeRetentionTest` confirmed the remembered
  workspace enabled and in front, the draft present in its partition, and the unsent message sent exactly once after revalidation.
- Found by those runs and fixed: the route state of a workspace was saved after the switch had reset the section (a switch lost
  the section it left); the sidebar's channels could briefly show the previous workspace's under identical ids; an explicit
  open of a workspace now goes Home as the old switcher did.
- Release-gate runtime race validation (core 696 JVM tests, 1 optional skip; app 48): `RuntimeRaceTests` holds a request in flight
  and runs the competing lifecycle step before releasing it (pause during the access listing, access lost during validation,
  regained access needing a fresh listing, reads/stream/direct writes/queued jobs refused after loss, 40-round random pause
  stress, a closed runtime refusing a late start). It found two real defects, both fixed with a failing-first test: a runtime
  closed by Disconnect could be reopened by a late enable, and `SyncEngine` dropped a job re-issued after `cancelAll` when its
  cancelled predecessor unwound late (a fast disable/enable could leave a workspace unvalidated, writes stayed closed).
  Mutation checks: the closed flag, the write-gate re-check and `closeAccess` clearing are each caught; the runtime's own
  lease re-checks are not isolated (the transport and scheduler guards overlap and stop a stale result first), so they are
  defence in depth without a separate proof.
- Known unresolved, not release-blocking: `DocumentEditControllerTest` lease-timing waits flake intermittently (about 3 of 8
  runs on the pre-release base as well); `ParityFlowTest` chat reaction/edit failures on reused installs (cold-process timing is
  a hypothesis, not diagnosed; a 3/6 versus 4/6 small sample proves neither absence of regression nor of leakage); hugeUnicode
  `TextSheetTest` remains an open separate task.
- Not exercised: a live Tower, a physical phone, real accounts, Android-granted background windows (the rotation is covered by
  source review and the shared refresher path, not timed), `TextSheetTest` hugeUnicode (separate task), push and administration.
  `ParityFlowTest` showed the previously known intermittent chat-edit failure shape only when repeated runs reused one install
  (consistent with accumulated sample state; not separately diagnosed); runs on clean installs passed three times in a row.

## Workspace administration and grants validation record (build 18, 0.7.0)

Scope: [workspace-administration.md](workspace-administration.md). Compared with the iPhone/Mac contract by reading its core, views and
documents; Android adds no backend route and changes no shared schema.

- Source: core 746 JVM tests (0 failures, 1 optional live-contract skip), app 65 JVM tests (0 failures), `lint` 0 errors. New: `AdministrationTests`
  (40, including channel-create grants and the activation guards), `ScopeSetupTests` (6), `AvatarUploadTests` (4) and Robolectric `AdministrationUiTest` (17, the real
  screens against the synthetic administration Tower with a real store, scheduler and signer). Coverage: exact request bodies and paths,
  validation before send, fresh `/me` before every write, an ordinary member refused with nothing sent, a direct channel grant manager limited to
  the channel they manage (`channel.manage` and scope roles never count), nested-group and cyclic-group rules, scope roles under the edit lease
  with a stale revision, a changed revision and a held lease refused without a write, delegation expiry/revocation/wrong installation/wildcard,
  activation recovery without a second installation, publishing add/rotate/disable/revoke, owner step-up as a refusal, failed writes with
  entries kept, saved-but-not-read-back shown as saved, authority revoked between the screen and the save, an unreadable `/me` turning controls
  off, a workspace switch while a form is in flight (including while the exact-resource read is outstanding) sending nothing and reporting
  nothing into another screen, a draft restored only over the values it was started from, and a finished create starting fresh.
- Mutation checks: 25 deliberate regressions (channel.manage counting as grant management, the non-administrator exact-resource check
  removed, the last look before send removed, the in-front check ignored, scope revision not compared, delegation expiry/revocation ignored,
  nested groups ignored, a saved group list authorising, a wildcard delegation covering activation, a stale draft restored, a finished create
  keeping its draft, a stale screen still current, an unreadable authority keeping the cached one, an activation claim ignoring the intent's
  origin or boundary, the activation guards ignoring path or host, the runtime guard letting any `/api/wapps/` path through, a foreign catalog
  entry being offered, and others) were each caught by a test.
- Independent review (a separate reader, code only) found real defects, all fixed with tests: a new publishing installation could reuse the
  previous installation's id and overwrite it; an old draft could undo another person's change; a saved-but-not-read-back create was shown
  as a failure and could be sent twice; a saved group list could count toward group-derived authority; a finished scope setup or activation
  could not be started again; a read-back could still send after a switch; an expiry could be built as `…ZZ`; an activation delegation with
  no app filter covered any app. Lint also found `InputStream.readNBytes` (API 33) in the avatar picker, now replaced.
- Dedicated Android emulator (API 36, synthetic data, no real identity, Tower or physical phone), each connected class run one at a time on the
  final source: `AdministrationFlowTest` 6 (member, group and channel grant through the screens; read-only member; a form in flight when the
  workspace in front changes sends nothing and keeps its entries; a delegate limited to its own installation; scope setup with the product
  template; activation signing only to the confirmed origin through the runtime's guarded transport), `MultiWorkspaceFlowTest` 4, `ConnectedAppTest` 2, `ParityFlowTest` 6, `ConnectionSettingsTest` 1, `NotificationInboxFlowTest` 1,
  `ThreadMenuFlowTest` 1, `BatchInteractionTest` 2, `OvernightFeedbackFlowTest` 3, `TaskHierarchyFlowTest` 3, `TextAttachmentFlowTest` 1,
  `DocumentReconciliationFlowTest` 5. In an earlier pass one `MultiWorkspaceFlowTest` test and one `OvernightFeedbackFlowTest` chat test timed out
  while the host was also building; both passed on two reruns and in the final pass (chat-timing signature of the known intermittents; not
  diagnosed further). In the final pass one `TaskHierarchyFlowTest` test (a task-list sync wait) timed out and passed on two reruns, the same
  task-list timing family as the known reused-install failures (not diagnosed). `BatchInteractionTest` failed once only because the test's own screenshot names had used up Android's 32 unique-name
  limit in shared storage; the captures were archived off the device and cleared. Browser, web, avatar-store, identity, upgrade-retention and
  process-death classes were not re-run for this change.
- Sidebar: the stacked sidebar had no entry for workspace management at all; each workspace's menu now has **Manage workspace**, which opens
  management for that exact workspace once it is in front.
- Not offered (no supported contract, as on the iPhone): group rename/delete, removing or promoting a workspace member, managed-app uninstall.
- Known limits of this work: no authenticated live Tower, physical phone or real account; the synthetic Tower follows the documented contract
  and proves the client, not Tower. A non-administrator cannot read the group directory, so group-derived channel authority they cannot show is
  treated as absent; a delegation is authored for one app and one destination (other filter combinations are displayed, not created); a grant
  row that lists no permissions and has level `manage` is accepted as grant management as on the iPhone (Tower still decides). Long member/group lists are drawn in full
  (search narrows them). Android push remains unsupported. The earlier known items are unchanged: `ParityFlowTest` chat reaction/edit failures on
  reused installs (cold-timing hypothesis only), `DocumentEditControllerTest` lease-timing intermittents, `TextSheetTest` hugeUnicode (separate
  task), the combined connected run crashing in Compose on this host so classes run one at a time.

## Independent review and release validation (build 18, 0.7.0)

A second reader, who had not written the code, reviewed the administration and activation code against the iPhone/Mac sources
(`WorkspaceAdministration.swift`, `GroupDirectory.swift`, its workspace-management and channel-access documents and views) and ran the
checks below on the final source.

- **Reported limits compared with the iPhone.** A delegation is authored for exactly one app, one scope and one channel on the iPhone too
  (`AdministrationCommand.delegation`), so that narrowness is shared, not an Android omission. Group-derived grant management: the iPhone's
  write path reads the administrator-only group list from its saved cache, and its screen feeds the scope's group rows into the same decision.
  Neither can show a non-administrator's group membership unless Tower returns it, so it is effectively absent there as well. Android now
  makes the screen and the write the same decision from one fresh directory read (the scope's groups fill the recipient picker only), and
  documents it. No iPhone-supported workflow was found missing; group rename/delete, member removal/promotion and app uninstall have no
  contract on the iPhone either.
- **Defects found and fixed** (with tests; each was a real behaviour, not style): a finished new publishing installation kept its generated
  id in the open editor, so an edit and a second save would have overwritten it (a failing-first test, and a mutation check that restores the
  old behaviour is caught); the channel access screen could offer a change for a group-derived grant that the write then refused; deleting
  a workspace accepted an empty typed name when the label was blank; the runtime's boundary guard let the two exact activation paths through
  over http, with credentials or with Tower's application header (the flow guard already refused them); `workspace.manage` did not offer the
  scope and channel controls the iPhone offers; member pickers did not search a full npub.
- **Activation reviewed.** The only way to obtain a signing target is `ConfirmedAutopilotOrigin.of`, from text the person typed; every
  activation call takes one. The flow guard checks method, scheme, host, port, exact path, no query, fragment, credentials or application
  header, and an exact body for the claim; the runtime guard refuses every other `/api/wapps/` path and any query; the transport never
  follows a redirect; a catalog entry naming another Autopilot is counted and not offered; the saved intent carries its origin and the full
  boundary (origin, signer, application, workspace) and is refused for any other, or from a closed screen; a retry processes that exact
  intent and repeats the same client request id. Claiming a saved intent reads no `/me` (it carries no authority of its own; the intent was
  created under administrator or delegation authority, and Autopilot and Tower decide it), as on the iPhone.
- **New coverage.** `AvatarPickerUiTest` (3, Robolectric with a stand-in system picker and a real PNG that carries a metadata chunk: consent
  before anything is prepared, cancel sends nothing, the stored object has no metadata chunk, the 8 MB limit, backing out). It does not
  exercise an unreadable (non-image) file, which Robolectric's graphics accept; the on-device `ImagePrivacyTest` covers that decoder.
  `AdministrationUiTest` grew to 20 (group-derived authority, typed-name deletion with exact body, publishing restart). The emulator
  `AdministrationFlowTest` grew to 7: a new channel is shared only with the person ticked, at the level chosen, with nothing pre-ticked.
- **Final source.** Core 746 JVM tests (1 optional live-contract skip), app 71 (0 failures), `lint` 0 errors, editor bun 19. Dedicated emulator
  (API 36, synthetic data), each class one at a time with fresh app data: `AdministrationFlowTest` 7, `BatchInteractionTest` 2, `ConnectedAppTest` 2,
  `ConnectionSettingsTest` 1, `DocumentReconciliationFlowTest` 5, `MultiWorkspaceFlowTest` 4, `NotificationInboxFlowTest` 1,
  `OvernightFeedbackFlowTest` 3, `TaskHierarchyFlowTest` 3, `TextAttachmentFlowTest` 1, `ThreadMenuFlowTest` 1, `AvatarStoreTest`, `BrowserFilesTest`,
  `BrowserNostrTest`, `EditorWebHostTest`, `ExcalidrawRenderTest`, `IdentityOnDeviceTest`, `ImagePrivacyTest`, `KeystoreBoxTest`, `RichContentTest`,
  `SandboxedHtmlTest` and `TextSheetTest` all passed on the single run made; `ParityFlowTest` failed one test (below).
- **The intermittent emulator timeouts, diagnosed to a bounded question: regression or not.** The same classes were run repeatedly with fresh app
  data on an idle host, on this source and on the source before the administration work (`25afc49`, built in a temporary worktree):
  `TaskHierarchyFlowTest` 1 failure in 5 on each (the same test, the same `waitUntil` for a live upsert to draw); `MultiWorkspaceFlowTest` 1
  failure in 17 on each (the same test, a message composed in the second Tower's workspace that never reached its store, with an empty outbox and
  a sendable workspace); `OvernightFeedbackFlowTest` 1 failure in 13 on this source and 1 in 8 on the earlier one (the same chat-newest-message test). The earlier reports of timeouts
  while the host was also building are therefore the same intermittents, present before this work and at similar rates; they are not caused
  by it. Their cause is not identified (the Multi failure with an empty outbox looks like a lost tap on the send control rather than a product
  race, which is a hypothesis only), they remain open, and these small samples neither prove the absence of a small difference nor justify a
  claim that every test passes. `ParityFlowTest` `reactionsGoByWireNameAnd…` failed in 4 of 6 runs on this source with fresh data (the same
  family and rate as the earlier 3/6 and 4/6 on the previous source); it, the `DocumentEditControllerTest` lease-timing waits and the
  `TextSheetTest` hugeUnicode test (which passed here) stay open.
- Not exercised: a live Tower, a physical phone, real accounts; delivery of the delegations, activations and publishing grants to a real Autopilot.

## Intermittent failure diagnosis (task c812ecc1, after build 18; source only, not released)

Method: each failure was reproduced first (class repeats on the dedicated emulator with fresh data per run; JVM repeats under CPU load),
the actual state was captured (semantics tree, store contents, composition enter/leave events, stack traces of the duplicate callback), and
the change was kept only where the captured cause was removed and the rate fell. Small samples; none of this proves live behaviour.

- **Chat edit dialog (`ParityFlowTest`): product defect, fixed.** The edit/delete dialog state belonged to the message row. A row that
  left the list (follow scroll, keyboard resizing the list) took the open dialog and the typed edit with it ("actions leave … edit=true"
  half a second after "dialog compose"). The dialogs now belong to the chat screen. Test `anOpenEditDialogSurvivesItsMessageScrollingOutOfTheList`
  fails without the change (3 of 3 runs).
- **Chat reaction chip (`ParityFlowTest`): product defect, fixed.** The follow-newest effect reacted only to `canScrollForward` flips; keyboard
  resize steps could overwrite its scroll request and leave the list short of the newest message (first item 38 of 41, follow on, no flip to
  ask again), so the sent message was not composed. It also observes the viewport height now. No test fails without this part (the Robolectric
  attempts did not reproduce the lost request); it is supported by the captured log only.
- **`ParityFlowTest` after the fixes: not clean.** Class runs on the final source: 4 of 20 failed (3 reactions test, 1 the new dialog test),
  against about half before. Not diagnosed: a tap that did not open the dialog although the button was on screen; an attempt to record the
  button's bounds before the tap changed the timing and the failure did not occur. Next step: log raw touch events and the button's laid-out
  bounds from the app (no test-side reads) in a failing run.
- **`DocumentEditControllerTest` lease timing: product defect, fixed.** `save()` and `takeover()` returned false when a person asked during
  the background version check (`reconciling`). Reproduced under load (6 of 40 and 3 of 40 repeats), 0 of 150 after; a new test holds the
  check in flight (fails without the wait). The wait is bounded (15 s) and no new background check starts until the action ends.
- **`TextSheetTest` hugeUnicode duplicate `INSERTED`: product defect, fixed.** After the editor split an over-long page it handed the field a
  shorter value; the input method then re-reported the field's longer buffer (`finishComposingText`) and the same edit was applied twice
  (stack traces captured). Fixed with `ChunkPageEdit`; unit test fails without the echo check; 2 of 20 under load before, 0 of 30 after.
  Separately the review-screenshot helper accumulated `name (n).png` until MediaStore refused a new copy (about 32), failing the text tests
  on a reused emulator (`pm clear` also removes ownership, so only a shell can delete the old rows); it now replaces its image.
- **`MultiWorkspaceFlowTest` / `TaskHierarchyFlowTest` / `OvernightFeedbackFlowTest`: not diagnosed.** Ten fresh-data runs each on the final
  source: Multi 0 failures, Hierarchy 1 (a "Subtasks 1" count after a live upsert did not settle in 20 s), Overnight 2 (a canvas swipe
  "Failed to inject touch input", and `aCanvasIsFullScreenWithItsControlsAtTheBottom`). Different places each time, no common cause found;
  small samples show neither a regression nor its absence. Next step: capture the count's source state at the Hierarchy timeout and the
  window/focus state at the injection failure.
- **Capture added for the undiagnosed flows (after build 19, test code only):** `FailureCapture.kt` wraps the body of `ParityFlowTest`,
  `TaskHierarchyFlowTest` and `OvernightFeedbackFlowTest`; when a flow fails it records, before rethrowing, the window and focus lines of
  `dumpsys window`, the sync engine's running/queued/errors, every task's stored relationship and child count, and the merged and
  unmerged semantics trees, into the app's external files `failure-capture/` and logcat tag `AmbCapture`. That separates "the stored
  count was right and the screen lagged" from "the stored state was wrong" (Hierarchy), and shows which window held focus at a tap that
  opened no dialog (Parity) or a touch that could not be injected (Overnight). It compiles; it has not been run on a device, and it
  does not fix or explain any of the three.
- JVM/lint on this source: core 747 tests (1 optional skip), app 74, lint 0 errors.

## Independent review of the four fixes and release validation (build 19, 0.7.1)

The four stabilisation commits were read line by line against the risks below before release.

- **Chat dialogs:** state sits in the chat screen keyed by the conversation target (connection, workspace, channel, thread), so a switch
  drops it and one conversation's edit can never be shown in another. The edit keeps the message as it was when Edit was tapped. Added in
  review: the dialogs close if access to the conversation is removed (they used to stay open).
- **Follow scroll:** the added viewport-height trigger still requires follow on, no drag or fling in progress and room to scroll; it changes
  nothing when the reader has scrolled up, and a request does not change the height, so it cannot loop. No test fails without this part
  (see above); this is review and the captured log only.
- **Save/Takeover wait:** cancellation and close end the wait and release the counter; the guards run after the wait, so a lease taken in
  the meantime is still refused (`HELD`) and takeover re-reads the lease it acts on. Found in review and fixed: a person's action could
  still be dropped in the instant between the background check's guard and its flag (the check now sets the flag and then looks for a
  waiting action), and when the 15 s bound passed the action returned false in silence (it now says "Still checking for a newer version…"
  and changes nothing). Tests: decline is visible and nothing is written; closing ends a waiting Save; a later Save works.
- **Text editor echo:** (build 19) only a value equal to the text the page was just split from was treated as the echo, and the next
  different edit cleared it. Known edge then: typing exactly the characters that were just cut off a split page, as the next input, was
  dropped as the echo. **Replaced after build 19 (source only, not in a release):** the echo window is now closed by an event rather
  than by comparing text. After a split the editor remembers the stale buffer the input method still holds; until the field has been
  composed with the returned page (`ChunkPageEdit.fieldShows`, called from a `SideEffect` after the text field) an unchanged stale
  buffer is dropped as the echo and any other value is read as an edit of that stale buffer and re-applied to the page as it is now
  (common prefix/suffix, moved out to whole characters). Afterwards every value is a person's edit, so the cut-off characters, or the same
  insert twice, are applied. Tests (`ChunkPageEditTest`, 18): exact content after a split, cut-off characters typed and repeated after the
  field shows the page, repeated echoes with a composition dropped, a keystroke in the gap applied once, a surrogate-pair edit and caret
  never cut, a fresh page applies its first edit, undo on an unsplit page restores the text, a replaced selection. Mutations checked: gap
  never closing, no rebase, no surrogate edge guard and a plain caret clamp each fail a test; dropping the early echo return is
  equivalent (an unchanged value rebases to nothing). Limit: the platform's own undo after a split reports the pre-split page text, which
  is applied as an ordinary edit (the tail then also sits on the next page); the page model has no cross-page undo. That the field's
  input buffer is reset by the time `fieldShows` runs rests on Compose composing the field with the new value in that pass; the unit tests
  model the sequence, they do not drive a real input method.
- Not resolved and not cleared by this release: the Parity tap that did not open the dialog (4 of 20), Hierarchy count settling (1 of 10),
  Overnight touch injection/full-screen (2 of 10), Multi (0 of 10). Small samples; the bounded next diagnosis stays as written above.
- JVM on the release source: core 749 tests (1 optional skip), app 77, zero failures. (After the editor change above: core 749, app 89.)


Workspace Report: Apps and current-origin direct route, private code File setup/adoption/chooser and separate remembered read-only capability. See [contract and validation](workspace-report.md). Requires the connected Tower report API; missing routes show unavailable. Synthetic checks do not establish live counts.

## Conversation inbox and indexed conversation search

Android now has an app-owned conversation inbox and title/body/phrase search over cached SQLite history. See
[query syntax, access rules and coverage limits](conversation-search.md). Mac delivery is reviewed separately.
Web and iPhone parity for this approved presentation/search change remain pending nightly catch-up; shared iOS
compatibility and Android checks do not establish iPhone delivery. Live authenticated member acceptance is separate
from the synthetic device regression evidence.

## Solo assigned-agent Deck navigation

Android Solo's assigned-agent row opens the existing authorized viewer–agent channel in Deck, using exact participant identities and cached navigation first. It never creates a replacement. Missing navigation metadata uses the existing scoped sync owner; unrelated channel hydration is not scheduled on tap. Account/workspace/assignment changes invalidate pending navigation. Mac delivery is tracked on the approved feature task. Web and iPhone parity remain pending nightly catch-up; no installed behavior is established by Android source/tests.

Bundled direct FIPS implementation and validation boundaries: [direct-fips-transport.md](direct-fips-transport.md). iPhone runtime integration and ordinary-browser direct FIPS remain parity gaps; source does not establish release/device acceptance.

## Instance connection QR

Android accepts signed instance-v1 public connection metadata by live camera, image import and paste, before workspace selection. Review is local; selected-route nonce proof precedes the existing Core chooser/create and separate app approval flow. Workspace-v3 and raw origins retain their existing paths. See [format, transport and verification boundaries](instance-connection-qr.md). Independent PNG/code/proof fixtures, rotated/repeated luminance frames and native emulator camera lifecycle/permission denial are covered. An actual disposable NStack/Postgres native journey is tested through an explicit socket bridge; physical phone optics and production mesh/HTTPS reachability remain field checks. Store publication is a separate release acceptance step.

## Solo Note to Self Deck navigation

Android Solo → Note to self opens the existing singleton-viewer channel in Deck using participant identity and cached metadata first. Missing metadata uses read-only scoped discovery; no replacement is created. Cached offline, uncached discovery, absent and ambiguous targets have actual-sidebar regression coverage. Mac source delivery is tracked separately. Web and iPhone retain their prior behavior pending nightly parity; Android source/tests do not establish live member or released behavior.

## Unified Apps destination

Android source combines the existing personal web/agent launchers and native Napplets in adaptive cards under Apps after Routines, before Solo. Deck welcome launcher stacks are removed without deleting records. Setup remains under Manage apps; existing native/browser policy and saved toolbox routes are preserved. See [Apps](apps-hub.md). Device, release and other-platform status are recorded on the feature task; source alone is not delivery proof.

## Account-owned agents across machines

Android build 167 added an [account roster and encrypted offline editor](owned-agent-edits.md) to Agents. Android source for build 172 unifies Agents: owned and workspace rows merged by key with All/Mine/Workspace filters and a local draft indicator, capability-gated Overview/Access/Activity/Autopilot/Advanced sections, and the `ambulando-agents-v2` per-agent owner profile (`p_`) with v1 read fallback and gated legacy edits. JVM and emulator checks pass; signed release, Zapstore publication and upgrade checks are the manager's. Mac host ownership, local validation, the 60-second heartbeat and durable acknowledgements require separate Mac verification. A simulated acknowledgement does not establish Mac delivery.

- Mac: the Swift host and editor must publish v2 `s_` snapshots and read `p_` before Android edits through v2; until then Android uses the v1 path. Mac source delivery is tracked on the feature task.
- Web parity remains open for scheduled catch-up. Verify the v2 fixture, encrypted draft interoperability, owner partitioning and offline recovery before enabling editing.
- iPhone parity remains open. The shared Swift library alone does not expose remote agents or editing in the iPhone Agents view.

## Delete Routine

Android exposes Delete Routine on each card and in the overview. Confirm the displayed name and revision, explain that scheduled and manual launches stop, and retain active work, run history and chat. Discard draft is local only. Check that a second client loses the card and launch actions on refresh and cannot save an interrupted edit against an archived parent. Include web and iPhone in nightly parity checks after Android and Mac.

## Routine agent step structured data

Android implements revision 2 of the Routine agent step structured data workflow on storage 6, 7 and 8: optional Expected Data (`version: 1`) typed variable form (`Text`, `Number`, `Percentage` 0–100, `List`), lossless Advanced mode for nested JSON Schema objects and lists of objects preserved across Form/Advanced view switches, optional validation (`validate`, `max_repair_attempts: 0|1`), read-only Agent prompt preview with Ambulando CLI instructions (`ambulando routines step-data set` / `get`), upstream `.data` input bindings, and expandable Runs saved-data inspection with raw JSON and targeted reads of omitted payloads from the optional v8 `routine_step_data` app table. The normal workspace schema alert offers v8 over reviewed v7 only. Deferring leaves existing editions and inline results available. Covered by JVM core tests (`RoutineStepDataTest`, `RoutineCanonicalFixtureTest`, `RoutineEngineLedgerCompatTest`, `RoutineLibraryApprovalTest`, `RoutineMacSampleCompatTest`) and Robolectric Compose UI tests (`RoutineStepDataUiTest`, `RoutineBuilderUiTest`, `RoutineRunRowsTest`). Source and simulated tests only: Android APK/Zapstore publication remains gated on core NStack/CLI/Mac executor verification, and Mac UI, web (`sol`), iPhone parity, and Phase 2 `For Each` parallel agents remain tracked on the originating feature task.
