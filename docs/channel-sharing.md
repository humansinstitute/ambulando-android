# Channel sharing on Android

## Identity search inventory

The boundary is the active connection, signer, application and workspace. Matching a string never authorizes a write. The shared search ranks exact, prefix and substring matches in that order. The searchable list is built before limiting what is drawn. Administration reads use TowerClient.list, which follows cursors and rejects partial pages. A failed read leaves a draft intact. Chat and comment lookup use their existing local-first, debounced remote suggestions.

| Entry point | Eligible source and default | Regression coverage |
| --- | --- | --- |
| New ordinary channel | Workspace members except the creator and readable groups. Empty, then View per selection | AdministrationFlowTest, ManagementTests |
| Manage channel → Access | Current direct grant or an ungranted actor or group. New entries start at View | AdministrationUiTest, AdministrationFlowTest |
| Members, Groups and member profile | Workspace directory and readable groups. No implicit selection | AdministrationUiTest |
| Add workspace member and outside group invitation | Explicit full public key and type. No public directory lookup | AdministrationTests, AdministrationUiTest |
| Group members and nesting | Workspace members or eligible child group. Reject existing edges and cycles | AdministrationUiTest, VisibleAccessTest |
| Scope access and app delegation | Exact scope principals or eligible workspace actors. No implicit channel grant | AdministrationTests, AdministrationUiTest |
| Chief of Staff | Workspace agents, current assignment | ChiefOfStaffUiTest |
| Task editing, row actions and bulk assignment | Task members, current assignment or unassigned. Only task intents | AssigneeTypeaheadTest, manual row and bulk checks |
| DM creation | Workspace participants or explicit public key. Empty | ManagementTests, manual picker check |
| Chat, comments and edits | Authorized members and visible agents subject to composer rules, recent defaults | MentionStore and composer suites |

## Shared examples

- Search for Alex after hundreds of unrelated names. Distinguish a person and agent named Alex by kind and identifier. A handle should resolve the same identity. Try touch, arrows, Enter and Escape.
- Select TrustedAgents, change View to Contribute, clear the query and remove the draft row. Cancel without writing. Retry an unavailable directory without losing the channel name.
- Give Brick direct View and a nested path to TrustedAgents with Contribute in a fixture. Removing direct access leaves a visible group grant. Detach one edge while retaining an independent path.
- Change a grant or a group between review and confirmation. Require a new review or refuse the stale operation. Exercise denied reads, refusal, lost replies, protected groups and custom permissions.

## What a review establishes

Ordinary creation sends one request with explicit grants. The NStack channel creation transaction also grants the creator access. A retry checks current names in the scope before creating. On an uncertain outcome inspect the existing channel and its grants first. DMs use the participant route.

Saved access changes target one principal. Custom, unknown and manager grants are preserved. Group and member inspection follows direct membership and child group edges to visible grants. It shows representative paths and does not compute effective permission unions or audience totals. Scope roles do not grant channel participation. A failed channel read contributes no channel name to the preview.

The client repeats the inspection before submitting a reviewed change. Reads and writes are separate requests. There is no verified atomic grant revision check, server last-manager guard, hypothetical effective-permission calculation or group deletion contract. A race after the last read remains possible. Synthetic fixtures cannot prove deployment or another account's effective rights.
