# Ambulando Test Fork

Build with `./gradlew -PtestFork=true :app:assembleDebug` or use `scripts/release-build.sh -PtestFork=true`. The package is `studio.otherstuff.ambulando.android.testfork`. The ordinary build (`studio.otherstuff.ambulando.android`) and its listing stay independent and unchanged. Use `zapstore-testfork.yaml` for Test Fork metadata. Keep Gradle builds in one checkout sequential.

## Architecture

The Test Fork uses the **exact same ordinary Android workspace catalog, per-boundary `WorkspaceRuntime`, SQLite partition, `SyncEngine`, `LiveStream`/paging, `OutboxSender`, `WriteSender`, `DocumentSaveRunner`, and Compose UI** as ordinary workspaces. There are no alternate screens, no parallel file cache, no separate outbox, and no hardcoded host.

- **Coexistence on one NStack host:** A single NStack connection can list and run both ordinary workspaces and encrypted workspaces side by side in the ordinary workspace chooser, sidebar, and switcher. Ordinary workspaces run untouched (`e1Session == null`).
- **Invitations:** After signing in, open **Add a workspace** and scan, import, or paste a named or open-code prewrapped v2 invitation (`wm-e1-invite` v2). The server origin is taken from the invitation (or entered/matched against an existing connection when omitted), verified via `/.well-known/nstack.json`, redeemed with the signed-in account, verified against the anchor/policy/epoch/grant chain, and registered in the ordinary `WorkspaceCatalog`.
- **Key custody & local state:** Verified E1 policy heads and epoch keys stay in a per-boundary Android Keystore-sealed file (`E1/v2/<boundary-id>.sealed`, device-unlocked AES-256-GCM, no-backup directory) and are zeroized in memory on pause/lock. Readable local SQLite partitions (`Store/Workspaces/<boundary-id>/ambulando.sqlite`) hold decrypted messages, tasks, document titles and S3 bodies, FTS search indexes, drafts, and queues (no SQLCipher).
- **Upgrade preservation from build 165:** On unlock, the Test Fork detects any build-165 `E1/<actor>/workspace.sealed` vault using catalog state/connections (no hardcoded host), migrates verified epoch keys into the per-boundary v2 vault, and imports any pending build-165 encrypted edits into the ordinary SQLite `outbox` and `writes` tables preserving their frozen signed manifests and ciphertext containers.
- **Transparent background verification/decryption:** `E1WorkspaceTransport` verifies signed kind-9338 manifests, route bindings, author claims, and AEAD containers in the background before any message, task, or document (including document titles and S3 `doc-body` containers) enters ordinary SQLite. Unsigned or unverifiable rows are quarantined with neutral notices and never fall back to server placeholders or plaintext.
- **Encrypt before network & fail-closed egress gate:** `E1WriteCodec` seals messages, task creates/edits/state transitions (`PATCH /tasks/:t`), and document creates/edits (uploaded to S3 as neutral `nstack-e1.bin` / `application/octet-stream` `NSTKE1B!` containers) before bytes reach the network, freezing ciphertext for retries and re-sealing after definite `409 stale_epoch` rotations. `E1RequestGate` validates every outgoing request and blob upload and fails closed before network on unsupported operations (comments, reactions, task assignment, files, attachments, audio, images, pins, message edits/deletes, agent mentions, server text search).

## Verification checks

Run the JVM core and app unit tests (both ordinary and Test Fork):

```sh
./gradlew :core:test --tests '*.e1.*' --tests '*SameTowerWorkspaceIsolationTests' --tests '*WorkspaceConnectionTest'
./gradlew -PtestFork=true :app:testDebugUnitTest --tests '*TestFork*' --tests '*AddWorkspaceConnectUiTest*'
```

If a web SDK checkout with `preparePrewrappedInvite` is available, generate a disposable synthetic history under gitignored `tmp/docs/handoffs/` and run `E1GovernanceTest`:

```sh
mkdir -p tmp/docs/handoffs/e1-check
export E1_SYNTHETIC_FIXTURE="$PWD/tmp/docs/handoffs/e1-check/history.json"
bun scripts/e1-synthetic-fixture.ts "$WEB_CHECKOUT" "$E1_SYNTHETIC_FIXTURE"
./gradlew :core:test --tests '*.e1.E1GovernanceTest'
rm -rf tmp/docs/handoffs/e1-check
```

## Encrypted-first regression journey

Use a disposable arm64 emulator and a synthetic identity. The journey injects a fixture transport for two HTTPS origins. The encrypted workspace is the only listing on the first host. The ordinary workspace starts paused on the second host. The standard connection form owns its insets and Cancel action. Screenshots are allowed on the trusted device.

```sh
./gradlew -PtestFork=true :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
journey=studio.otherstuff.ambulando.app.EncryptedWorkspaceJourneyTest
runner=studio.otherstuff.ambulando.android.testfork.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e class "$journey" "$runner"
```

For a debug upgrade check, build the 166 app from 35537b46 with the updated journey test, using the same debug certificate for both versions. Run the first command below on 166. The seed test enables the workspace through Choose workspaces if 166 leaves it paused. Install the newer app and test packages with `adb install -r` without clearing data. The second command unlocks the same isolated directory offline and checks cached task and document titles without redeeming again.

```sh
adb shell am instrument -w -e class "$journey" -e upgrade seed "$runner"
adb shell am instrument -w -e class "$journey" -e upgrade verify "$runner"
```

The journey taps Add with an active encrypted workspace and checks the ordinary form. Before entering a code it temporarily removes the active catalog entry to simulate reconciliation, then restores it and checks Cancel. Run with `-e upgrade baseline` on 166 to isolate that regression. The catalog gap is deliberately injected.

A cold worker with only a background read credential defers encrypted partitions until unlock. On the first open after upgrade, the app clears unverified wire previews left by earlier builds and resets history progress for affected message channels. Verified content and pending edits stay in the same partition.

A missing epoch interrupts the read before SQLite advances its cursor. A retry can repair older temporary notices at the same server version. A malformed signature or binding still quarantines the row. Relationship pages must project both the parent and child tasks. Thread labels come from verified roots in the owning channel, even when effective history supplies the root after the thread.
