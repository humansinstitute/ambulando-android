# Ambulando Test Fork

Build with `./gradlew -PtestFork=true :app:assembleDebug` or use the standard release wrapper with `-PtestFork=true`. The package is `studio.otherstuff.ambulando.android.testfork`. The ordinary build and its listing stay independent. Use `zapstore-testfork.yaml` for fork metadata. Keep Gradle builds in one checkout sequential.

The fork adds **Open encrypted test workspace** after ordinary sign-in. Paste a private v2 link from the isolated pilot. Both account-bound and open invitations contain the inviter's pins. The acceptance request contains only signed events. The older interactive v1 flow is unsupported. Joining requires a connection. Reading a workspace does not grant write access.

The pilot uses one invited workspace per local account and the hosted web pilot's application namespace. Its channel selector, tabs, editor and sync are separate from the ordinary workspace screens. The ordinary transport refuses direct connections to the pilot host. The E1 view only creates thread roots, tasks and documents and edits tasks and documents. It does not offer files, attachments, audio, images, agent instructions or rich document editing. Use the web editor for unsupported document formats and mentions.

## Local state

The Android account vault controls access. A device-unlocked Android Keystore key protects the verified policy and epoch keys under the account's no-backup directory. The encryption context binds the backend, account and application. Lock revokes the account session and closes the projection. Channel names and IDs are routing data. The separate workspace cache and pending writes keep ciphertext, signed events and structural fields. The E1 surface bypasses ordinary SQLite, search and draft indexes.

The selected tab loads cached records first and checks policy and revisions in the background. Refresh after reconnecting. A write freezes a signed manifest and encrypted container before submission. Retries reuse them and preserve the original revision and row version. A denied, conflicting or stale edit stays queued and can block later submissions. There is no automatic rebase. A later epoch requires a valid grant and continuous authenticated policy and epoch chains. A new invitation cannot replace the pinned head. The pilot fails closed on unsupported policy transitions.

## Compatibility checks

The content fixture is a projection of NStack's public `workspace-encryption-e1-vectors.json` from commit `32f4e08a935bdadaeff3807bd0807a362fcfe4f2`. For the later prewrapped v2 protocol, use a web checkout with `preparePrewrappedInvite` and its dependencies installed. Generate fresh synthetic history including rotation using the web SDK.

```sh
mkdir -p tmp/docs/handoffs/e1-check
export E1_SYNTHETIC_FIXTURE="$PWD/tmp/docs/handoffs/e1-check/history.json"
bun scripts/e1-synthetic-fixture.ts "$WEB_CHECKOUT" "$E1_SYNTHETIC_FIXTURE"
./gradlew :core:test --tests '*.e1.*' --tests '*SameTowerWorkspaceIsolationTests' --tests '*WorkspaceConnectionTest'
```

The hosted and Android instrumentation checks are opt-in. Use dedicated test accounts, private disposable links and an isolated emulator. Never place links in command arguments or test reports. Discard the generated fixture after testing.
