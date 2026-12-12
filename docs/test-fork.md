# Ambulando Test Fork

Build with `./gradlew -PtestFork=true :app:assembleDebug` or use the standard release wrapper with `-PtestFork=true`. The package is `studio.otherstuff.ambulando.android.testfork`. The ordinary build and its listing stay independent. Use `zapstore-testfork.yaml` for fork metadata. Keep Gradle builds in one checkout sequential.

After signing in, open **Add a workspace**. Scan a QR code, choose a QR image or paste a raw v2 invitation or private link. Review the workspace identifier and confirm to join. Joining requires a connection. Both account-bound and open invitations carry inviter pins. Interactive v1 invites are unsupported.

The fork restores one encrypted membership per local account. Select it from the workspace chooser or sidebar switcher. Use the channel directory to open conversations, reply in threads, and create or edit tasks and supported rich documents. The encrypted backend uses the hosted web pilot’s application namespace. Write access depends on the verified policy and server authorization. Files, attachments, audio, images and agent mentions are unsupported. The ordinary transport refuses direct connections to the pilot host.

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

On a disposable debug fork installation, place the synthetic history in the app’s no-backup directory as `synthetic-history.json`. Run `EncryptedWorkspaceJourneyTest#joinWriteReopenAndLock` against an empty account. Its in-process transport supplies signed web governance history and stores the Android client’s encrypted writes. The test covers confirmation, shared screens, an offline write, an access denial, retry, lock and switching between backends with identical workspace IDs. Force-stop the app and run `reopenCachedWorkspaceOffline` with instrumentation argument `verifyOfflineRestart=true` and networking disabled to verify cached reads in a new process. Hosted ACL enforcement, storage and device camera capture need separate validation.
