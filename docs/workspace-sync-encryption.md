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

## Not yet wired (follow-up)

State fetch on connect (marking workspaces encrypted), key unwrap on login/sync, sealing in the chat/doc/task/file senders, decrypting in sync before the local database, rotation and member-key publication, creating an encrypted workspace, and UI. Docs, tasks, comments, thread titles, reactions, canvases and profiles stay refused while NStack returns `unsupported_crypto_capability` for them. Until the rest lands the guard blocks, rather than leaks, any write into a workspace marked encrypted.

The vectors file is a byte copy of NStack's `docs/contract/fixtures/workspace-sync-encryption-v1-vectors.json`, regenerated with `scripts/generate-sync-enc-vectors.ts`. Refresh it by copying, never by editing.
