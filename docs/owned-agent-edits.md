# Account agents on Android

Agents shows **My agents across machines** above the workspace directory. Only a validated snapshot supplies an editable target. Directory entries, profile metadata and workspace roles never create links. The host must independently establish ownership or require explicit linking there. Android has no host adoption or permission API.

## Account boundary

The selected connection's canonical NStack origin and unlocked direct signer identify the account. The mailbox is shared across that account's workspaces at that origin. Switching the active boundary disposes the editor and cancels the keyed SyncEngine work. The mailbox checks the session before signing, before transport and after responses. It uses the ordinary transport, including the existing FIPS policy where applicable. No workspace signature, app grant, background signer or alternate service is used.

The namespace is `ambulando-agents-v1`. Read `/api/v4/user/private/ambulando-agents-v1` from the first page, following every `next_after` with a newly signed exact URL. The host owns `s_` snapshots and the editor writes `e_` requests. Both suffixes are the first 60 lowercase hex characters of SHA-256 of the concatenated host and agent hex strings. Each encrypted JSON object binds version 1, owner, key, decimal revision, host, agent, machine label, config hash, request ID and status to the four editable fields. Build 166's signed array draft is a separate fixture format and never goes on this wire.

## Offline and conflict behaviour

- The app keeps an atomic ciphertext cache and one sealed local outbox file per edit slot in no-backup storage partitioned by origin, owner and namespace. No decrypted profile or editor state is saved to the Android instance bundle.
- Opening Agents schedules a foreground scan. While connected and foregrounded, the client checks every 15 seconds while Agents is open or a queued edit needs delivery. Unavailable routes leave queued edits local. A host normally sends snapshots every 60 seconds. Explicit offline or a last-seen time more than 180 seconds ago shows Offline.
- Save changes only name, display name, about and instructions. It preserves the base hash and uses a fresh UUID and the next edit revision. The form warns against secrets and rejects common credential patterns. Free text cannot reliably identify every secret. Never enter credentials.
- PUT signs the exact JSON body containing only expected revision and ciphertext. A transport receipt leaves the edit pending. After lost responses or conflicts the client reads the slots again. It never bumps an old draft to a newly observed revision automatically. If another device won the same slot, discard the conflicting local draft to reveal that device's edit.
- A changed base blocks stale delivery. Review the current host values before creating a replacement edit. The host must compare its live configuration under its own write lock, preserve grants and credentials, and acknowledge durable application, rejection or conflict by echoing the request ID. Android cannot verify a host's local write independently.

## Verification

Run `:core:test --tests '*AgentMailboxTest' --tests '*OwnedAgentEditTest'` with Gradle. The optional live test uses `AMBULANDO_AGENT_TEST_ORIGIN` and creates two encrypted synthetic slots under a random disposable account on that origin. Private records have no delete operation. The Android instrumentation class `AccountAgentsDeviceTest` exercises the cached offline profile editor using an isolated store.
