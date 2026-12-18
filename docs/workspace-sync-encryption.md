# Workspace sync encryption (`nstack-sync-v1`), Android

Optional, fresh workspaces only. Absent/null encryption state means a legacy plaintext workspace and nothing changes for it. Independent of E1.

## Implemented (core, `core/.../wsenc/`)

- `WorkspaceCipher`: AES-256-GCM, random 96-bit nonce, AAD `nstack-sync-v1\n<workspace>\n<epoch>\n<type>\n<context>`, envelope JSON and the `NSSYNC1` file blob container. Known-answer tests reproduce NStack's `workspace-sync-encryption-v1-vectors.json` byte for byte (`core/src/test/resources/wsenc/`).
- `WorkspaceInvite`: client-side secret invite derivation (HMAC wrap and proof key pairs) and the kind 33361 redemption proof, cross-checked against the reference `deriveSyncInviteKeys` and `verifySyncInviteProof`. No shared vector exists for invites yet.
- Context validation mirrors the reference `syncAad`: lowercase UUID workspace, the ten known types, epoch 1..2^31-1, no control characters; envelope `ct` is 17 bytes to 1 MiB.
- `WorkspaceKeyWrap`: NIP-44 v2 wrap and unwrap of epoch keys, verifying workspace and epoch inside the plaintext.
- `WorkspaceKeyRing`: historical read keys per origin/signer/namespace/workspace, writes only at the current epoch, missing key raises `KeyMissing` (wait, never plaintext).
- `EncryptedWorkspaceGuard`: consulted by `TowerClient` before signing every request. For a workspace marked encrypted it refuses plaintext fields, unsealed bodies, unsupported routes and non-blob file bytes. Unmarked workspaces are unaffected.
- App: `KeystoreWorkspaceKeyStore` seals cached keys with a non-exportable Android Keystore key (no unlock required so background sync can decrypt), bound to the boundary.

## Wire rules enforced by the guard (from the NStack contract and routes)

- Message edit sends `row_version` only (`expected_row_version` and `id` are rejected by NStack on this route), with `enc` and `message_signature`.
- Profile `PUT /sync-encryption/profiles/:actorId` and invite create/redeem/revoke routes carry only the fields the backend accepts; no secrets, labels or clear names.
- The encrypted flag is sticky and durable (`EncryptedWorkspaceGuard.observeServerState`): a later `enabled:false`, 404 or error never returns a workspace to plaintext.
- Membership, scope/channel creation and grant routes are still refused locally until a client flow exists for them.

## Wired into the app (chat, attachments, joining)

- **Discovery.** `WorkspaceSync.learnEncryption` runs when a workspace is refreshed (after the scopes read, before any channel content is read). It calls `WorkspaceEncryption.refresh`, which reads `GET /workspaces/:id/sync-encryption`, marks an `enabled:true` workspace encrypted for good (`EncryptedWorkspaceGuard`, persisted in `KeystoreEncryptedWorkspaceMarks`), advances the ring to the server epoch and unwraps every `my_keys` entry through the unlocked identity's NIP-44 (verifying workspace and epoch). While the identity is locked, keys already on the device keep working and new ones wait. A 404, error or `enabled:false` never turns protection off.
- **Waiting.** A missing key for the current or a record's epoch raises `KeyMissing`. Channel catch-up stops without projecting anything, the outbox row stays `RETRYING` (`waiting_for_key`, no request frozen, nothing sent), and the state is re-polled (`waitForWorkspaceKey`, 20 s). New keys re-read the workspace channels.
- **Reads.** `ChatAPI.messagesPage`, `TowerAPI.message`, the send/edit acknowledgements and the record-sync gate (`WorkspaceEncryption.openCoreRow`) open `metadata.sync_enc` (AAD `message`/channel:message) before anything reaches SQLite. The stored row has the plaintext `body`, the decrypted `metadata`, and no envelope, so it equals the row a legacy workspace produces. A plaintext, tampered or relocated row in an encrypted workspace is dropped, never shown. Record-sync rows of unsupported sealed surfaces are not stored.
- **Chat send.** `OutboxRequest.buildSealed`: client-allocated `id` = outbox id, body and metadata (attachment descriptors) sealed at the current epoch, kind 33358 signature over `nstack-sync-v1:<sha256 of canonical envelope>`, structural `mentions` (`type`,`npub`), `attachments:[{storage_object_id}]`. `409 stale_encryption_epoch` / `encryption_rotation_required` refresh the state, drop the frozen bytes (`unfreezeOutbox`) and re-seal the same id; `unsupported_crypto_capability` and `plaintext_write_rejected` are permanent.
- **Edits.** `WriteSender` MESSAGE_EDIT re-seals at every attempt with `row_version`, the stored decrypted metadata, a `message_id`/`revision` signature, and label-free mentions.
- **Attachments.** In an encrypted workspace `TowerAPI.store` sends the neutral `storage/prepare`, seals the bytes to the returned object id (`NSSYNC1` container), uploads through the NStack object route and completes with the hash of the stored container. Downloads (`downloadAttachment`) open the container with the key of its epoch and cache only plaintext; large/multipart transfers are bypassed.
- **Everything else is guarded.** Docs, tasks, comments, thread titles, reactions, canvases, profile writes and App Data writes are refused locally by the guard (`EncryptedWorkspaceRefused`) before any request is signed.

App wiring: `AmbulandoApplication.onCreate` configures `WorkspaceEncryption` with `KeystoreWorkspaceKeyStore` (no-backup `wsenc/keys`) and the guard with `KeystoreEncryptedWorkspaceMarks` (`wsenc/marks.bin`).

## Known limits

- The first write to a workspace relies on discovery having run (or the persisted mark). A workspace that has never been discovered on this device is treated as plaintext.
- Creating an encrypted workspace, publishing wraps for new members, rotation, invites and the encrypted display names are backend/Mac flows; this client only consumes keys. Docs, tasks, comments, reactions, thread titles and search stay unsupported until NStack and this client implement them.
- A new key re-reads channels from the start (`force`), which is heavier than an incremental catch-up.
- Live-event single-message fetches that hit a missing key throw `KeyMissing` and are recovered by the key-wait poll's channel re-read.

The vectors file is a byte copy of NStack's `docs/contract/fixtures/workspace-sync-encryption-v1-vectors.json`, regenerated with `scripts/generate-sync-enc-vectors.ts`. Refresh it by copying, never by editing.
