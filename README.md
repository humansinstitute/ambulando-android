# Ambulando for Android

A native Kotlin / Jetpack Compose client for a Wingman Tower. Android 10 or newer and an arm64 device are required.
Main navigation, chat, tasks, documents, files, search, Deck and workspace surfaces are native. The document and
Excalidraw editors use bundled web editors; WApps open in the isolated in-app browser.

Create a Nostr identity on this phone or import your own, protect it with a PIN, then choose a discovered Tower and explicitly enable an accessible workspace. Manual HTTPS entry remains available.
Membership and permissions come from Tower; a new identity needs its own invitation. New identities are saved directly
in Keystore-backed encrypted storage without displaying the secret. There is currently no key export or recovery:
a phone-created identity is lost if the phone or app data is lost, or its PIN cannot be recovered. For imported identities,
keep your existing backup.
Updates signed with the same release certificate retain the identity, connection, history, drafts and unsent work.

See [Garmin recorder setup, protocol and build instructions](docs/garmin-recorder.md) for the Vivoactive 6 remote.

## Workflows

- Several workspaces (on one or more Towers) enabled at once, each with its own runtime and storage; workspace → scope → channel selection across chat, tasks, documents and files; independent section navigation per workspace. The [sidebar](docs/sidebar-navigation.md) keeps workspace shortcuts and Solo fixed above scrolling scopes and DMs.
- Thread artefact workspace with retained editors, pinned history, a searchable + browser and exact saved-revision context in hidden Send metadata. New thread exposes artefact selection before the first Send, with a visible revision target and native File/Doc tagging; selection stays local until the first message succeeds, then carries into the created thread.
- Chat conversations, replies, mentions, reactions, signed edits/deletes, privacy-stripped image and file uploads,
  per-conversation drafts and a durable retrying outbox. Large pasted text becomes a `.txt` attachment with a paged
  editor, offline recovery and sent-file version history. [Public agent progress](docs/agent-progress.md) includes current
  status, latest updates, expandable ordered history and reconnect recovery.
- Task lists/boards, creation, state/priority/assignee changes, comments and conflict handling.
- Native rich-document reading, bundled lossless editing with edit leases and durable drafts, comments, preserved drafts with reviewable three-way merges, explicit takeover, saved versions, and `[[` wiki linking with create-and-link ([reconciliation](docs/document-reconciliation.md), [wiki links](docs/wiki-links.md)).
- Files and folders, uploads, hash-verified downloads, explicit Save to Files through Android’s document picker, local previews and Android sharing.
- Notification inbox shared with other Ambulando apps: unread badge, filters, read/dismiss/archive, tap-through, offline reading.
- Local search; Deck activity, personal pins, recent channels, canvases and WApp/agent launchers.
- Native canvas viewport and naplets, task relationships, native Excalidraw previews and bundled board editing.
- [Generic File napplets](docs/generic-napplets.md) in Apps: install existing HTML Files, run supported capabilities, and load new apps or UI revisions without rebuilding the Android client.
- [Workspace Report](docs/workspace-report.md) in Apps, with a private code File and a separate read-only aggregate capability; unavailable until the connected Tower supports the report API.
- Daily Metrics in Apps, with private NStack File data and [device-local approval controls](docs/napplet-approval.md) for verified napplet code and bound access.
- Context references, agents/activity, Toolbox, scope/channel management and an HTTPS browser with explicit NIP-07 consent and [NIP-44 v2 encryption/decryption](docs/browser-nip44.md).

Android OS push uses Firebase Cloud Messaging on Google-services phones, with no second app. It requires actual
Firebase Android configuration, matching configured Tower support and Android notification permission.
See the [phone/server setup guide](docs/android-push-setup.md); installed source alone does not establish live delivery.

See [feature status and validation](docs/parity-matrix.md). Feed, FIPS transport, pipeline/session
viewers and workrooms are not supported. WApp configuration
and personal agent configuration remain in the web app.

## Privacy

There is no analytics SDK or advertising. Tower traffic is HTTPS, signed over the exact request; redirects are refused.
Identity material is sealed using Android Keystore and a PIN-protected vault. Backups and device transfer are excluded.
Photo attachments are decoded and re-encoded without camera/GPS metadata. See [privacy](docs/privacy.md) for storage,
public-profile requests, browser isolation and optional background reads.

Previously received records remain readable when access is removed, with editing disabled. Server deletion tombstones
still remove records. Keeping a local copy grants no future server access. Disconnecting stops using that Tower's data and moves it to a private recovery folder; removing the identity deletes it.

## Grandparent Chat

A separate native family-chat app shares this core and UI source. It remembers one explicitly selected existing
conversation, with its own package, identity and caches. See [setup, build and validation](docs/grandparent-chat.md).

## Build

Use JDK 21, Android SDK platform 37.2, the pinned Gradle wrapper and Bun for the locked editor dependencies:

```sh
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug --max-workers=2
(cd web-editors && bun install --frozen-lockfile && bun test test)
```

Set the SDK path in an untracked `local.properties` or `ANDROID_HOME`. Run instrumentation on a dedicated emulator:

```sh
./gradlew :app:connectedDebugAndroidTest --max-workers=2
```

Debug builds can explicitly select isolated, labelled synthetic data using the `studio.otherstuff.ambulando.SAMPLE_DATA`
boolean launch extra. Release builds ignore that extra and cannot enter sample mode. Never use a personal device or
real identity for fixture tests.

See [release and public-export procedure](docs/releasing.md). Do not push private development history to the public
repository. Source is MIT; **brand artwork is excluded** and must be replaced in forks. See [NOTICE.md](NOTICE.md).

Cross-app private Tower discovery and native connection announcements share the existing kind-33356 protocol. See [discovery, namespace and retry behavior](docs/workspace-self-index.md).

Chat refactors must preserve [required avatar profile cards](docs/chat-profile-cards.md).
