# Private NSites on Android

Open a channel ZIP in Files or follow its File mention. Choose **Install private NSite**. Review the account, workspace, File revision, digest and every HTTPS destination. An installed app can read its own local data and send it to any of those destinations. A digest establishes agreement with the File record. Decide whether you trust the author separately.

Choose **Trust and install**, then open the app from Apps or enter its full alias in Browser. HTTPS links to that alias select the same tab. Opening another workspace, losing access, locking or removing the installation closes the tab. Back up important data before choosing **Manage apps → Remove from Apps**. Removal deletes the installed archive and asks WebView to delete its profile. WebView can defer or refuse deletion. Reinstalling creates a new profile even for the same File and alias. Updating in place preserves saved data.

Under **Apps → Manage apps**, choose **Review synced NSite** to inspect a private link from another device. The link grants no local trust. You can also find it under **Add app → Explore**. A saved File shortcut opens its matching local installation in the current workspace.

Choose **Options → Update to latest** on an installed NSite to download the current File again, even at the same revision. After verification, choose **Trust and update** to reopen it with the same storage profile. The current revision must still match its original digest. A new digest needs a newer revision.

From Files, open a newer revision of the same File and choose **Review NSite update**. Check the destinations again. An update must keep the alias and source channel. Cancellation or a corrupt package leaves the previous installation in place. Access to a different File with the same alias does not grant access to the old profile.

For imports, check the alias and destinations before choosing **Choose files once**. Android then lets you select documents for that request. Cancel to share nothing. Camera, microphone capture and folder selection are unavailable in private tabs. Generated backups still use Android’s save picker. Close and reopen the app to load the verified archive again.

## Key approvals

Review the alias and request before choosing **Deny** or **Allow once**. Two broader choices apply only to this installed version in the current account and workspace.

- **Remember** saves one type until revoked, including across restarts. Signing covers every event of the displayed kind, including different content. Kind 27235 can authorize reads and writes across the app’s approved destinations. Public key access, self-encryption and self-decryption are separate types.
- **Allow all key requests for this app** for **60 minutes**, **24 hours** or **1 week** lets the app read your public key, sign any valid event as you, and encrypt or decrypt your own data without another prompt. It can send that data to its approved destinations. The timer starts when you approve. Requests never extend it. Locking or restarting the process ends it early. The remaining time above the app rounds up to the next minute. Previously remembered types remain in effect.

Both choices apply to matching requests already waiting. Neither expands network access or allows file imports. The bar above the app shows active permissions. Choose **Revoke all** there to clear both types of approval for this installation. This cannot undo actions the app already took.

## Packaging

Use a ZIP up to 8 MiB containing exactly two root members. Both must be UTF-8, stored or deflated, with no archive comment. Keep inline HTML, CSS and scripts in `index.html` (16 MiB maximum). The `nsite.json` manifest is limited to 16 KiB.

```json
{"version":1,"name":"Garden","alias":"garden.ambulando","origins":["https://api.example.org"]}
```

Use a lowercase label of 1–13 letters, digits or interior hyphens. Supply an empty array for an offline app or up to 16 distinct HTTPS origins with no path or trailing slash. The only legacy exception is the exact digest-pinned offline archive and page already trusted by Mac build 360.

The package runs in a persistent WebView profile scoped to the workspace boundary and File. Package data never enters the general Browser profile. Native fetch accepts buffered HTTPS requests to declared destinations with public IPv4 addresses, explicit credentials, no cookie jar, no proxy and no redirects. Request and response bodies are limited to 8 MiB. Up to four private fetches can run across tabs. Excess requests fail immediately. Remote scripts, frames, form submissions and page network loads are disabled. A kind 27235 event must have one URL tag targeting an approved destination. Server roles still govern schema and data access.

## Device verification

Use a disposable emulator and the isolated debug application. Build with `./gradlew -PisolatedArtefactTest=true :app:assembleDebug :app:assembleDebugAndroidTest`. Install both APKs. Run `PrivateIsolationTest` for profile persistence and replacement, file consent, network denial, bridge limits, dialogs and revocation. For the optional admin fixture, stage an authorized deployment ZIP in the debug application's cache as `deployment.zip` using `adb shell run-as` and pass its verified File SHA-256 as instrumentation argument `digest`. Run `PrivateFileInstallTest` in the sample environment and `PrivateDeploymentTest` with the disposable signer. The latter replaces HTTP transport with an in-memory signed-request validator. Neither test needs an operator account. Remove the staged bytes afterwards. Keep private packages outside source and test assets.

To exercise the read-only discovery check, set `PRIVATE_DISCOVERY_ZIP`, `PRIVATE_DISCOVERY_HASH` and `PRIVATE_DISCOVERY_ORIGIN` to an approved ZIP path, its verified SHA-256 and the exact first declared HTTPS origin. Set `PRIVATE_OFFLINE_ZIP` to the original offline package for compatibility testing. Run `./gradlew :core:test --tests 'studio.otherstuff.ambulando.core.browser.*' --rerun-tasks`. The discovery test only requests the public NStack discovery document. The optional checks perform no package work without their inputs.

### Updating from Apps

Choose **Update to latest** on a private shortcut to reopen its path, query and fragment after approval. Android checks the shortcut against the verified package alias before offering trust and again at launch. Updating from the installed File card opens the alias root. A same-revision refresh reuses the installation profile and replaces its viewers without evicting unrelated tabs, even when all 12 slots are occupied.
