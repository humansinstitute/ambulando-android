# Private NSites on Android

A private NSite is a channel File named `*.nsite`. The extension selects the installer whatever type the upload recorded, including `application/octet-stream`; `application/vnd.ambulando.nsite+zip` is also recognised. The extension never grants trust: installation requires the authorised File record, its size, SHA-256 and the strict package check below. A legacy `*.zip` package still installs and updates. An ordinary ZIP stays an archive: it shows only a quiet **Install as private NSite** action, which explains that the ZIP is not a package and installs nothing.

## Install once, then open the app

Open the `.nsite` File in Files or from its mention and choose **Install private NSite**. Review the account, workspace, File revision, digest and every HTTPS destination. An installed app can read its own local data and send it to any of those destinations. A digest establishes agreement with the File record. Decide whether you trust the author separately.

**Trust and install** opens the app and adds one App card. The card is bound to the workspace and File (`file:<workspace>/<file>`) and shows the alias, for example `tracker.ambulando`. Installing again restores a removed or archived card for the same File. A legacy alias card saved for the same root address lends the new File card its name, thumbnail and position. The alias card itself stays unchanged in the shared library, so clients that only understand alias cards keep working; Android hides it while this workspace shows a File card for that alias, including after uninstalling. In other workspaces, and for alias cards with a path, a publisher or permissions, the alias card stays visible and opens only a matching installation in the current workspace. Opening Apps never rewrites the library by itself.

Tapping the card, or entering `https://<alias>/` in Browser, opens the installed version from verified local bytes. There is no repeated review and no network wait. This works offline while the File, its channel and the workspace remain accessible in local state and the account is unlocked. A card for a File in another workspace asks you to switch workspace; it never opens another workspace's installation or data. A card for a declared `.nsite` File not installed on this device, or for a legacy ZIP this device trusted before or that was shared as an NSite, opens its review directly. A card for any other File, including an ordinary ZIP, opens File details. Private aliases never fall back to the web.

Opening another workspace, losing access, locking or uninstalling closes the app's tabs, including a new version that is still loading for an update.

## Card options

- **Open** opens the installed version, even when an update is available.
- **Update to revision N** appears when a newer File revision is known; otherwise **Update to latest** downloads the current File again to repair the local copy.
- **Open source File** returns to the `.nsite` File with its history, download and **Open** actions.
- **App details** shows the alias, account, server, workspace, File, installed revision, update state, digest and network destinations.
- **Permissions** lists network destinations and this version's remembered or timed key approvals, with **Revoke all**.
- **Uninstall from this device** deletes the installed archive and asks WebView to delete its profile. WebView can defer or refuse deletion. Back up important data first. The App card, the source File and other devices stay. Reinstalling creates a new profile.

Under **Apps → Manage apps**, choose **Review synced NSite** to inspect a private link from another device. The link grants no local trust. You can also find it under **Add app → Explore**.

## Updates

Opening Apps or launching a private app schedules one targeted, coalesced background check of the installed Files' current metadata. Launch never waits for it. A newer revision marks the card **Update available · revision N**. Confirmed loss of access (HTTP 403 or 404) is recorded locally, closes the app and stops offline launch. Offline or transient failures keep the cached state. The verified archive and profile stay on the device but cannot be opened; if access is granted again, ordinary File sync restores the installation without a new download. Uninstall to delete them. Checks run when Apps opens or the app launches, so revocation takes effect then, or at the next File sync.

An update always downloads fresh bytes, bypassing the export cache and the installed archive. Review the revision change, digest and destinations, then choose **Trust and update**. Android rechecks the File record after approval. The new version then loads in a new viewer beside the old one. Only after it finishes loading does Android record the installation; it then closes the stale tabs, deletes the previous archive and ends the previous version's key approvals. Clear **Keep saved key permissions** at review to drop standing approvals instead of carrying the same saved operations to the new revision. This option requires the same verified File version author on both versions, the same installation and an unchanged manifest. Timers always end. Older installations without author metadata require fresh approvals. The storage profile and saved data stay. The new version starts with that data while it loads, so changes it makes to its saved data remain even if the update is then not completed; the trust dialog says so. If the download, verification or viewer launch fails, or you cancel, the previous version, its archive and its open tabs stay and Apps reports what failed. The new viewer never evicts another tab: when all 12 tabs are open and none shows this app, Android declines the update and asks you to close a tab first.

An update must keep the File, alias, source channel and scope, and must be a newer revision. The same revision is accepted only with identical bytes, as a repair. Android keeps the newest trusted revision and digest per File, even after uninstalling (an installation from an earlier build records it on uninstall), and refuses rollback or same-revision substitution. A File whose revision is older than the trusted one is reported as such (for example "Revision 1 is older than trusted revision 2."), not as an access problem. Another File claiming an installed alias is refused and never reaches the original profile.

Private NSites, their discovery links and their updates are limited to standard workspaces. An encrypted workspace (E1 or sync encryption) fails closed: no install, update or discovery row. An existing verified installation still opens from local bytes while its access remains.

For imports, check the alias and destinations before choosing **Choose files once**. Android then lets you select documents for that request. Cancel to share nothing. Camera, microphone capture and folder selection are unavailable in private tabs. Generated backups still use Android’s save picker. Close and reopen the app to load the verified archive again.

## Key approvals

For sharing, any installed NSite can call `window.nostr.nip44.encrypt(peerHex, plaintext)` or `window.nostr.nip44.decrypt(peerHex, payload)` with a 32-byte hex public key. For another account, verify the app, direction and peer key each time. **Allow once** authorizes only that request. **Deny** rejects it before encryption or decryption. Remembered self permissions and timed approvals never cover peers.

Review the alias and request before choosing **Deny** or **Allow once**. Two broader choices apply to the installation in the current account and workspace.

- **Allow until revoked** saves one type until revoked, including across restarts. Signing covers every event of the displayed kind, including different content. Kind 27235 can authorize reads and writes across the app’s approved destinations. Public key access, self-encryption and self-decryption are separate types.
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

Use a disposable emulator and the isolated debug application. Build with `./gradlew -PisolatedArtefactTest=true :app:assembleDebug :app:assembleDebugAndroidTest`. Install both APKs. Run `PrivateIsolationTest` for profile persistence and replacement, file consent, network denial, bridge limits, dialogs and revocation. For the optional admin fixture, stage an authorized deployment ZIP in the debug application's cache as `deployment.zip` using `adb shell run-as` and pass its verified File SHA-256 as instrumentation argument `digest`. Run `PrivateFileInstallTest` and `PrivateSiteLifecycleTest` in the sample environment and `PrivateDeploymentTest` with the disposable signer. The latter replaces HTTP transport with an in-memory signed-request validator. Neither test needs an operator account. Remove the staged bytes afterwards. Keep private packages outside source and test assets.

To exercise the read-only discovery check, set `PRIVATE_DISCOVERY_ZIP`, `PRIVATE_DISCOVERY_HASH` and `PRIVATE_DISCOVERY_ORIGIN` to an approved ZIP path, its verified SHA-256 and the exact first declared HTTPS origin. Set `PRIVATE_OFFLINE_ZIP` to the original offline package for compatibility testing. Run `./gradlew :core:test --tests 'studio.otherstuff.ambulando.core.browser.*' --rerun-tasks`. The discovery test only requests the public NStack discovery document. The optional checks perform no package work without their inputs.

### Updating from Apps

Choose **Update to latest** on a private shortcut to reopen its path, query and fragment after approval. Android checks the shortcut against the verified package alias before offering trust and again at launch. Updating from the installed File card opens the alias root. A same-revision repair reuses the installation profile and replaces its viewers without evicting unrelated tabs, even when all 12 slots are occupied.
