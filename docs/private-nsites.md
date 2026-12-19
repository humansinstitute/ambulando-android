# Private NSites on Android

Open a channel ZIP in Files or follow its File mention. Choose **Install private NSite**. Review the account, workspace, File revision, digest and every HTTPS destination. An installed app can read its own local data and send it to any of those destinations. A digest establishes agreement with the File record. Decide whether you trust the author separately.

Choose **Trust and install**, then open the app from Apps or enter its full alias in Browser. HTTPS links to that alias select the same tab. Opening another workspace, losing access, locking or removing the installation closes the tab. Back up important data before choosing **Manage apps → Remove from Apps**. Removal deletes the installed archive and asks WebView to delete its profile. WebView can defer or refuse deletion. Reinstalling creates a new profile even for the same File and alias. Updating in place preserves saved data.

Open a newer revision of the same File and choose **Review NSite update**. Check the destinations again. An update must keep the alias and source channel. Cancellation or a corrupt package leaves the previous installation in place. Access to a different File with the same alias does not grant access to the old profile.

For imports, check the alias and destinations before choosing **Choose files once**. Android then lets you select documents for that request. Cancel to share nothing. Camera, microphone capture and folder selection are unavailable in private tabs. Generated backups still use Android’s save picker. Close and reopen the app to load the verified archive again.

## Packaging

Use a ZIP up to 8 MiB containing exactly two root members. Both must be UTF-8, stored or deflated, with no archive comment. Keep inline HTML, CSS and scripts in `index.html` (16 MiB maximum). The `nsite.json` manifest is limited to 16 KiB.

```json
{"version":1,"name":"Garden","alias":"garden.ambulando","origins":["https://api.example.org"]}
```

Use a lowercase label of 1–13 letters, digits or interior hyphens. Supply an empty array for an offline app or up to 16 distinct HTTPS origins with no path or trailing slash. The only legacy exception is the exact digest-pinned offline archive and page already trusted by Mac build 360.

The package runs in a persistent WebView profile scoped to the workspace boundary and File. Package data never enters the general Browser profile. Native fetch accepts buffered HTTPS requests to declared destinations with public IPv4 addresses, explicit credentials, no cookie jar, no proxy and no redirects. Request and response bodies are limited to 8 MiB. Up to four private fetches can run across tabs. Excess requests fail immediately. Remote scripts, frames, form submissions and page network loads are disabled. Each request for a public key, signature or self NIP-44 operation requires a fresh decision. A kind 27235 event must have one URL tag targeting an approved destination. Server roles still govern schema and data access.

## Device verification

Use a disposable emulator and the isolated debug application. Build with `./gradlew -PisolatedArtefactTest=true :app:assembleDebug :app:assembleDebugAndroidTest`. Install both APKs. Run `PrivateIsolationTest` for profile persistence and replacement, file consent, network denial, bridge limits, dialogs and revocation. For the optional admin fixture, stage an authorized deployment ZIP in the debug application's cache as `deployment.zip` using `adb shell run-as` and pass its verified File SHA-256 as instrumentation argument `digest`. Run `PrivateFileInstallTest` in the sample environment and `PrivateDeploymentTest` with the disposable signer. The latter replaces HTTP transport with an in-memory signed-request validator. Neither test needs an operator account. Remove the staged bytes afterwards. Keep private packages outside source and test assets.

To exercise the read-only discovery check, set `PRIVATE_DISCOVERY_ZIP`, `PRIVATE_DISCOVERY_HASH` and `PRIVATE_DISCOVERY_ORIGIN` to an approved ZIP path, its verified SHA-256 and the exact first declared HTTPS origin. Set `PRIVATE_OFFLINE_ZIP` to the original offline package for compatibility testing. Run `./gradlew :core:test --tests 'studio.otherstuff.ambulando.core.browser.*' --rerun-tasks`. The discovery test only requests the public NStack discovery document. The optional checks perform no package work without their inputs.
