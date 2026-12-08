# Personal Inbox on a typed workspace

Existing (typed) workspaces keep their IDs, data and typed API. They cannot use the core Inbox: core resources, `app-member-private-child.v1` and exact installation require a core workspace, and no typed-to-core conversion exists. The typed Inbox uses only existing typed contracts: a private typed channel, explicit channel grants and an additive typed App Data manifest. NStack gains no endpoint, table or type.

## Why the invariants hold

- Typed authorization is explicit grants on the exact channel; roles, labels and npubs are never consulted, and channel listing is grant-filtered. A channel granted only to the owner and the assigned Chief of Staff is invisible and unwritable to every other member, including workspace owners without a grant.
- App Data `container` policy checks a registered channel permission on the row's container channel. The manifest aliases three verbs: read = `channel.read`, human = `channel.write`, producer = `comment.create`.
- Human tables (`inbox_bindings`, `capture_items`, `capture_selections`, `capture_handoffs`) require the human verb; producer tables (`capture_preparations`, `capture_proposals`, `proposal_options`) require the producer verb. Proposals, options and selections are append-only; one selection per `(capture_item_id, processing_generation)`.
- Owner grant: `channel.read, channel.write, channel.manage, channel.grants.read, channel.grants.manage` (no `comment.create`, so the owner cannot forge proposals). Chief of Staff grant: `channel.read, comment.create, channel.grants.read` only (the last lets the agent verify, before it works, that nobody else can reach the channel; it grants no power to change grants). It never holds `channel.write`, `channel.manage` or `channel.grants.manage`. Nobody else may hold any grant on the channel. The client reads the grants and refuses the channel before every use (as `GoalsSpace` does).

## What differs from the core Inbox

- Handoff is three idempotent steps (selection row, destination message with a deterministic client request id, handoff row) replayed forward from a durable intent, not one transaction: typed App Data batches cannot include a typed chat message. One choice per generation stays server-enforced.
- `revision_history`, foreign keys to messages/threads and `same_creator` are not expressible; the single-producer grant replaces `same_creator`.
- A capture is an ordinary typed message in the Inbox channel.

## Installation and approval

`tools/build-typed-inbox-schema.mjs` generates `ambulando-typed-inbox-v1.json`: one profile per frozen installed base (today version 2, `a1372dc9…`, the Deck manifest) targeting version 3 (`45e24eef…`). An unknown installed state is never extended. `TypedInboxInstaller.state()` reads the installation (read-only `capabilities`) and classifies the workspace.

The general client transport refuses `registration`, `manifest` and `manifest/approve`. The one exception is the workspace manager's explicit review in the Inbox: the owner sees exactly what the bundled manifest adds, keeps and permits with its full checksum, and one tap runs `TypedInboxApproval`. It stages the bundled version (`PUT manifest`, idempotent), requires Tower to return exactly the bundled digest, approves that version (`POST manifest/approve`) and reads the installation back. A staged version is immutable, so approval cannot bind to different content; Tower enforces `workspace.manage`. The flag carries the exact base of one workspace and one application and admits only `{base}/manifest` and `{base}/manifest/approve`: no registration, no other app, no other workspace. Whether the person may approve is Tower's decision (`workspace.manage`); the owner label only decides whether the review is offered. Cancelling the dialog never contacts Tower, a changed installed base or a checksum that differs aborts before anything is approved, and nothing is written to the Inbox until the installation reads back as exactly the approved profile. A failed approval leaves local captures and the outbox untouched. Tier-2 broker delegation is not used: its grants match domain, user and session only and are not consent to an exact schema.

Reads and writes of the Inbox tables select the approved profile with the `x-nstack-app-data-manifest-version` header; older clients keep reading their own profile (verified with Tower's `verifyReadProfile` and against the real backend).

## Android discovery and recovery

Opening Inbox renders cached captures immediately while its scoped foreground job checks the installation and hydrates
the private channel. Missing local channel evidence does not establish that the remote Inbox is absent: Android discovers
the existing channel and verifies its exact grants before reading it, without creating a replacement or changing grants.
Installation evidence updates the open screen through catalog observation. Foreground and network return retry the open
Inbox, and a successful targeted refresh clears its prior notice. Empty cached rows during loading, denial or unsupported
sync are shown as unchecked rather than “Your Inbox is clear”; cached cards and queued captures remain available.

HTTP authorization, installation compatibility and realtime health are separate from device connectivity. The global
update warning can describe an unrelated scoped read. Connection diagnostics retain bounded method/route templates and
HTTP status, including App Data capabilities/table reads, without deployment, namespace, record identifiers, bodies or
authorization material. Neither cached installation evidence nor a successful request by an agent establishes a human
device's current permission. Read-only refresh does not approve a schema or bypass a denied request.

## Evidence

Behaviour that depends on the server was run against Tower's real routes, App Data engine and authorization over a disposable PostgreSQL (channel isolation from owner role, manager groups, scope grants and sibling channels; both directions of the human/producer split; chat idempotency; a claim race; revoked and reassigned agents; the exact requests the Android engine sends, replayed). The Android engine's reaction to lost replies and crashes at each step of claim, send and finish runs against an in-process fake. Operational scripts and recorded wire stay in ignored task evidence, not in the product source.

## Platform parity (Mac, iPhone, web)

Android is first. A native client needs, in order: the generated `ambulando-typed-inbox-v1.json` (digest `45e24eef…900ab`) verified on load; the space (find the channel by owner metadata only, exact owner and agent bundles, refuse anything else); the typed tables client (Inbox profile header, unfiltered queries narrowed client-side, no `container_id` filter); the engine (stable local channel key so queued captures survive; capture = typed message then `capture_items` row, both idempotent; claim, send, finish selection with the stored signature; failed destination fails the handoff and bumps the generation; retry; reassignment from the Settings assignment, never a second picker); the manager's review and exact-checksum approval; and hiding the Inbox channel and its scope from navigation and Deck activity. The recorded wire and the real-backend scripts (kept with the task's operational evidence) are the acceptance fixtures: replay them against Tower's real routes.

## Runtime (typed Connect)

A typed workspace has no per-Inbox agent enrolment. The assigned agent already holds its exact channel grant, so "Connect" only pins the Inbox runtime to Autopilot for the agent Settings assigned (one runtime-only write to the owner's binding); it never assigns or picks an agent. When the Settings assignment already carries an Autopilot runtime the Inbox derives it and shows no button.

## What is live, and what is not

Capture, the local outbox, the owner's Inbox space and the manager's in-app review work from this build. Capture to proposal on an existing typed workspace is **not live** until two gates are passed by their owners, in this order:

1. **Schema approval.** The workspace manager opens the Inbox, chooses "Review the Inbox update" and approves version 3 (`45e24eef…900ab`) after reading the checksum. Until then captures stay on the phone and the Inbox says so.
2. **Host activation.** The Autopilot host serving the workspace must run a build that contains typed intake (`cd58103` for mention-time admission, `b840cc8` for discovery without a mention). Activating it is an operator restart of that Autopilot process; nothing in this client or in the approval triggers or authorises it. The Chief of Staff agent needs its profile enabled for the workspace manager, and the workspace subscription must carry the connection, workspace, app and manager.

## First admission and captures made before assignment

A capture sent before any Chief of Staff is assigned (or while the host is away) is sent with its exact original body and nothing is added later: assigning the agent from Settings writes no message and no capture row. The host admits it without rewriting the signed source or posting a second chat message. It learns the Inbox channel from the owner's mention, or, with no mention, by its own scan of the channels the agent can read, which runs about every five minutes. Expect first admission of such a capture up to five minutes after the host has the build. An agent that is not the assigned one, or whose grant is not exactly the pinned bundle, is never served.
