# Unified Agents and account agent profiles on Android

Agents shows one list merged by agent public key from two sources:

- **Mine**: agents with a verified host snapshot in the signed-in account's encrypted private records.
- **Workspace**: the current workspace's installations and agent members.

Android marks unsent edits with **Edit saved here**. Only clients that host agents offer **This device**.

**All** shows the union. Search matches names, about text, machine labels, host and agent keys, and capabilities. Rows show the avatar from the existing profile directory, host presence (Online or Offline), workspace activity (Working), edit state and source badges. The list renders local SQLite rows and the sealed mailbox cache immediately. Directory, launcher and mailbox refreshes run through the existing sync scheduler.

Detail sections use one order and appear only with matching authority or capability:

| Section | Shown when | Contents |
| --- | --- | --- |
| Overview | always | Presence, edit state, about. The profile editor appears only for Mine |
| Access | Mine or Workspace | Account ownership, the existing inbox-update permission for installations, workspace membership |
| Activity | Workspace | Reported activity for this agent in the current scope |
| Autopilot | an HTTPS personal-agent launcher or reported installation capabilities | Capabilities and Open in Autopilot |
| Advanced | always | Public key. For Mine: agent key, profile format, each verified host binding with protocol and presence, instructions |

Edit authority comes only from a verified host binding in the owner's own namespace. Workspace identity, roles, directory entries and profile metadata never grant it. Android does not create or adopt agents. Spending uses the optional v2 extension below.

## Account boundary

The selected connection's canonical NStack origin and unlocked direct signer identify the account. The mailboxes are shared across that account's workspaces at that origin. Losing access to one workspace removes only that workspace's rows. Account agents remain. Switching account, origin or lock state rebuilds the state and cancels keyed SyncEngine work. Every step checks the session before signing, before transport and after responses. Requests use the ordinary transport and the existing FIPS policy where applicable. No workspace signature, app grant, background signer, public relay or alternate service is used.

## Wire contract

Both namespaces use the existing owner private-record API: `GET /api/v4/user/private/<namespace>` from the first page, following every `next_after` with a newly signed exact NIP-98 URL. Writes use `PUT .../<key>` with a body containing only `expected_revision` and `ciphertext`, NIP-44 sealed to the owner. Every record is the Swift `AccountAgent` Codable JSON with `v` = 1 and the same 14 base fields: `v`, `owner`, `key`, `revision`, `host`, `agent`, `name`, `displayName`, `about`, `instructions`, `base`, `status`, `request`, `machine`. Readers tolerate unknown fields. Ordinary profile writes add none.

| Namespace | Key | Writer | Meaning |
| --- | --- | --- | --- |
| `ambulando-agents-v1` | `s_` + first 60 hex of SHA-256(UTF-8 host hex + agent hex) | host | Per-host snapshot and receipt |
| `ambulando-agents-v1` | `e_` + the same suffix | editor | Per-host edit request |
| `ambulando-agents-v2` | `s_` as above | host | Verified host snapshot and receipt. Its presence signals v2 support |
| `ambulando-agents-v2` | `p_` + first 60 hex of SHA-256(UTF-8 lowercase agent hex) | editor | The single desired owner profile for that agent |

The host creates the initial `s_`. The first edit creates `p_` at `expected_revision` 0. There is never more than one owner profile per agent. A `p_` record copies `host`, `machine` and `base` from the one verified host snapshot. It changes only the four allowlisted fields and carries `status` `pending` and a fresh request UUID. The avatar and host-local settings are not part of the record and are kept. Shared vectors live in `core/src/test/resources/agents/ambulando-agents-v2.json`. Their keys were computed independently with `shasum`.

## Edit states

Host presence (from the host's `status` and a 180-second last-seen window) is reported separately from the edit state:

- **Pending**: the profile is saved or delivered, and no matching host receipt exists yet.
- **Up to date**: no edit, or the host's `s_` echoes the request with `applied`.
- **Failed**: the host echoed the request with `rejected`.
- **Conflict**: the host echoed `conflict`, the host's `base` changed under a pending edit, the target binding disappeared, or another device won the CAS.

Editing needs exactly one verified v2 host binding for the agent, either fresh or previously cached. With several hosts the profile is read-only, so the target cannot be ambiguous. A lost PUT response is resolved by the next full scan. A 409 rescans without uploading. Android never rebases an old draft onto a newly observed revision automatically. If another device won, discard the local draft to reveal that device's edit.

## Migration from v1

- Agents with no v2 host snapshot keep the v1 per-host path for reading and editing. This preserves older hosts and old clients. With several v1 hosts the agent is read-only.
- Once any v2 host reports the agent, v1 edits are closed. Queued v1 drafts are no longer uploaded.
- An unsent v1 draft, or a delivered v1 edit still pending, holds back upload of the v2 profile. The editor loads the legacy values. **Save edit** queues the v2 profile and explicitly drops the unsent v1 draft or marks the delivered request as reviewed. **Keep host values** resolves the legacy edit without a new profile. Reviewed request IDs (UUIDs only) are stored in the v2 partition.
- There are no blind dual writes. Each edit goes to exactly one namespace.

## Offline behaviour

The app keeps an atomic ciphertext cache and one sealed outbox file per edit slot in no-backup storage, partitioned by origin, owner and namespace. No decrypted profile or editor state is saved to disk or to the instance bundle. While connected and foregrounded, the client checks every 15 seconds while Agents is open or an edit is queued. Unavailable routes leave edits local. The form warns against secrets and rejects common credential patterns. Free text cannot reliably identify every secret, so never enter credentials. The host must compare its live configuration under its own write lock, preserve grants and credentials, and acknowledge by echoing the request ID. Android cannot verify a host's local write independently.

## Verification

- JVM: `./gradlew :core:test --tests '*AgentProfilesTest' --tests '*AgentMailboxTest' --tests '*OwnedAgentEditTest'`. These cover the shared fixture, migration hold and explicit replacement, delivered-legacy review, offline save, lost reply, competing-device 409, receipt states, multi-host gating, owner rejection, origin and account partitions, lock, and the directory merge, filters, section gating and workspace access removal.
- Device: `AccountAgentsDeviceTest` covers a cached offline edit and reopen through to the host receipt for both a v1 and a v2 host, and filter switching with the phone and tablet panes. `AgentsNavigationDeviceTest` opens the unified screen. Run these with `-PisolatedArtefactTest=true` so an installed release build and its data are untouched.
- The optional live test in `AgentMailboxTest` uses `AMBULANDO_AGENT_TEST_ORIGIN`. Private records have no delete operation.

## Managed spending on a compatible v2 host

An owner can check personal credit independently of spending authority. Neither the account balance nor a profile edit grants permission. A unique fresh host snapshot may include `spending` with owner hex `payer`, a 64-character lowercase hex `authority` digest and `state` (off, active, expired, revoked or insufficient_credit). Optional fields are `duration` in seconds, `expiresAt` in Unix seconds and the successful command UUID in `request`. Unknown or absent permission evidence disables controls. Legacy grants without a known term have no automatic renewal.

An explicit action copies the unchanged host profile into the normal encrypted pending p_ envelope. It omits spending and includes only one `spendingRequest` with integer v=1, matching owner, host, agent, request UUID and decimal-string revision, payer equal to owner, the current authority, action (approve, renew or revoke), duration (86400, 604800, 1814400 or 0 for forever, also 0 for revoke), and createdAt in Unix seconds. The owner signs the encrypted compare-and-set using NIP-98. Profile edits strip both extensions. A command cannot change profile text. Pending requests expire after 180 seconds and are never silently rebased. Only the nested host receipt confirms success.

The Mac host validates the grant, payer, model scope and current authority at execution. A notification cursor or heartbeat alone must not change authority. Commands do not extend prior limits by inference. The Android display uses the last reported state, with expiration inclusive at the first instant of the deadline. A disconnected device cannot confirm revocation.

## Review across refreshes

An open editor keeps the host and profile generation that supplied its initial values. A heartbeat preserves the draft. If the binding, generation or outstanding edit changes, the owner can copy unsaved text and reopen to review the new state. Changing workspace, app, agent or account closes the editor. The mailbox rechecks the original base under its lock before queueing a save.

## Signed management profile interoperability

The internal v3 codec is under fixture testing. The shipped profile editor still uses v2. The two formats have separate namespaces. Never retry a failed v3 command as a v2 profile.

The v3 private record contains an owner self-encrypted Nostr event. The owner signs a profile command and the agent signs its snapshot. The verifier compares the complete target against independently supplied pins, checks the signed slot revision against the record and a prior revision, and limits commands to 24 hours. A successful private-record PUT only acknowledges storage. Confirmation requires a matching signed applied snapshot with the same request and requested values. A receiver must persist its high-water mark, check the current base and validate authority before applying an operation.

Use the Swift command fixture in `core/src/test/resources/agents/management-swift.json` with its fixed test clock. The receipt test uses a synthetic agent. These checks do not demonstrate live host support.
