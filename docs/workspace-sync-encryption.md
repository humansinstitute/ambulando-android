# Workspace sync encryption (`nstack-sync-v1`), Android

Optional, fresh workspaces only. Absent/null encryption state means a legacy plaintext workspace and nothing changes for it. Independent of E1.

## Implemented (core, `core/.../wsenc/`)

- `WorkspaceCipher`: AES-256-GCM, random 96-bit nonce, AAD `nstack-sync-v1\n<workspace>\n<epoch>\n<type>\n<context>`, envelope JSON and the `NSSYNC1` file blob container. Known-answer tests reproduce NStack's `workspace-sync-encryption-v1-vectors.json` byte for byte (`core/src/test/resources/wsenc/`).
- `WorkspaceKeyWrap`: NIP-44 v2 wrap and unwrap of epoch keys, verifying workspace and epoch inside the plaintext.
- `WorkspaceKeyRing`: historical read keys per origin/signer/namespace/workspace, writes only at the current epoch, missing key raises `KeyMissing` (wait, never plaintext).
- `EncryptedWorkspaceGuard`: consulted by `TowerClient` before signing every request. For a workspace marked encrypted it refuses plaintext fields, unsealed bodies, unsupported routes and non-blob file bytes. Unmarked workspaces are unaffected.
- App: `KeystoreWorkspaceKeyStore` seals cached keys with a non-exportable Android Keystore key (no unlock required so background sync can decrypt), bound to the boundary.

## Not yet wired (follow-up)

State fetch on connect (marking workspaces encrypted), key unwrap on login/sync, sealing in the chat/doc/task/file senders, decrypting in sync before the local database, rotation and member-key publication, creating an encrypted workspace, and UI. Until these land the guard blocks, rather than leaks, any write into a workspace marked encrypted.
