# Release procedure

Source lives in the GitHub repository (`github` remote, branch `main`). Commit and push there normally; never force-push.
Operational records stay out of Git: `tmp/`, plans, handoffs, evidence, logs, signing material and device records are ignored (see `.gitignore`).

## Standing Android delivery requirement

Android updates must go through to actual Zapstore release publication as part of delivery, using the existing
certificate and existing authorized publisher identity/signing flow. A source commit or local APK alone does not complete an update.
Do not request a second confirmation solely for publication when the update is authorized. Report concrete signer
or admission blockers accurately; never widen policy, probe owner keys or substitute signing identities. Coordinate
with any existing release owner and inspect current public versions before assigning the next build.

## Validate the source

1. Preserve existing work and commit the tested tracked tree. Review the feature matrix and known limitations.
2. Run core/app tests, editor preservation tests, full release lint (`./gradlew :app:lintRelease`) and the dedicated-emulator workflows.
   Assembly runs only vital lint checks. Review full lint for API calls unavailable at the minimum SDK. Separate synthetic,
   read-only host contract checks and actual authenticated member UI evidence.
3. Check source, licenses/artwork notices, public metadata and the final APK for secrets/private identifiers.
4. Increment the Android version code. Keep the application ID and signing certificate stable so upgrades retain data.

`release-build.sh` reads the APK-only PKCS12 signing store from outside Git and its password from the macOS Keychain.
It does not print credentials. A release must pass `apksigner verify --verbose --print-certs`; record its public
certificate fingerprint and APK SHA-256. Signing material, passwords and recovery details must never be committed.

## Push source

Commit the tested tracked tree on `main` and push it to the `github` remote with a normal push. Before pushing, confirm
`git status` shows no ignored/private material staged, set author and committer explicitly if inherited `GIT_AUTHOR_*` or
`GIT_COMMITTER_*` values would leak a private identity, and do not add coauthor trailers. Never rewrite published history without
explicit authority. Keep private operational evidence in the ignored `tmp/docs/handoffs/` directory.

## Publish assets and Zapstore events

Publish the verified APK and checksum as GitHub release assets. Keep `zapstore.yaml`, including the intended public
publisher npub, at the public default-branch HEAD. The publisher is the Nostr identity pinned in that manifest; its package and Android certificate are unchanged. Future releases use the enrolled native AP Vault release helper (`scripts/publish.ts` in that checkout) and its `docs/PUBLISHING.md`. Prepare the verified public APK's application/asset/release triple, sign, independently verify, publish, and read back the exact reviewed events. The active certificate-owner proof already exists: ordinary releases must not generate new C1 ownership proofs. Renewal and further ownership changes require their own reviewed operation.

The following `zsp` notes describe unsigned preparation and historical publishing behavior; they do not grant the retired previous-publisher authority. Do not regenerate or replay old-owner proofs.

`zsp` is built from its pinned release into a Git-ignored directory (`GOBIN=<ignored dir> go install github.com/zapstore/zsp@v0.4.17`), never installed from an unverified download. `SIGN_WITH=<public-npub> zsp publish <config> --offline` emits the unsigned events and the upload manifest without any key. An externally held signer can sign the unsigned events emitted that way. Do not export a private
identity, use an owner's identity as a substitute, or place a bunker secret in the repository. The app/release/asset
events are kinds 32267/30063/3063; Blossom upload authorization uses 24242. Optional certificate linking uses 30509
and needs its own signer authority.

Publication is complete only after the relay accepts the signed events, the release can be retrieved, asset URLs work,
and the application listing resolves. A signed local APK or local event file is not publication. Keep validation and
publication evidence separate from product source.

Release builds exclude Android generated VCS metadata so private development revisions stay local.
The APK signing certificate SHA-256 is `95ae1a491e106931a25296797a6e99a9efe95a9e935609e98403afb8e91b816d`.

## Zapstore specifics learned in practice

- `zsp publish --offline` accepts only a local APK path (remote GitHub sources make network calls and are refused). Emit the
  unsigned events from the local APK, then replace the asset's `url` tag with the immutable GitHub release asset URL before
  signing; the `x` hash and `size` tags keep describing the same bytes. Verify the download hash and size before publishing.
- Sign the asset event first, then the release naming the signed asset's real id, then the app event. The release event
  should carry an `a` tag naming the app (`32267:<publisher pubkey>:<app id>`), as the first accepted release did; `zsp`
  0.4.17 does not emit it.
- The relay may answer `pending: the listing will be saved once its checks pass`. Acceptance and relay read-back are not store
  visibility: check the public listing separately and report it as it is.
- Build 18 check of what a person actually sees: the Zapstore Android client (opened once on the emulator) listed the new version under
  Latest releases and its app page showed 0.7.0 with Open and Uninstall (the package was installed), while the zapstore.dev web page,
  rendered in a headless browser, said the app was not found. The client reads the relay events; the web listing evidently does not
  follow the same path yet. Report each as observed; neither is proof of general store availability or of what the release `a` tag changes.
- Build 19 check: after the relay accepted the three events and returned them, the Zapstore Android client (opened once on the emulator) listed
  Ambulando 0.7.1 under Latest releases. The emulator already had build 19 installed from the APK, so the check mark beside the version shows the
  installed version matches; it is not evidence of a store-mediated fresh install. The zapstore.dev app page returned HTTP 200 but its HTML carries
  no version text to read, so web visibility was not established either way.

## Ownership changes

An Android certificate-owner proof is certificate-wide. After transfer to another Nostr owner, retire previous-publisher signing/publication procedures and any retained old-owner proof events. A newer old-owner proof can reverse the network's owner selection even though the Android certificate is unchanged. Use the new owner's authorized AP Vault release path and verify current certificate claims immediately before signing and publication; fail closed on an incomplete or conflicting snapshot. Do not copy an old broker helper into a new release without this gate. The Android repository contains no automated Zapstore publisher; external release tooling must enforce this check.
