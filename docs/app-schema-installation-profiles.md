# Ambulando schema installation profiles

Shared contract for every Ambulando client (Android, Mac, iPhone, web) that installs or opens the fresh NStack app schema. The artifact `core/src/main/resources/app-schema/ambulando-core-v1.json` is the source; clients ship it byte-identical and must not copy `manifest.version` as a constant.

## Why

NStack stores each approved manifest version once (`manifest_version_reused`) and installs only `expected_version + 1` over the exact current hash. Personal Inbox added seven tables to the released 60-table manifest without changing its version, so already installed workspaces could not upgrade. Profiles offer the same reviewed content at the next free version instead.

## Artifact

`contract` stays `org.ambulando.schema.v1`. `manifest` and `manifest_sha256` are the fresh-install profile. `installation_profiles` lists every accepted exact pair:

```json
[
  {"manifest_version": 1, "manifest_sha256": "27e264507703e01a5496ea7b0ffa1c81e911d7a7ceda8b93f6d824ea10c46100",
   "install_from": [{"manifest_version": 0, "manifest_sha256": null}]},
  {"manifest_version": 2, "manifest_sha256": "fedf80bf8452b7030cd300a6881eddba56baf7cbe73f23955b7a1dc22ff7238a",
   "install_from": [{"manifest_version": 1, "manifest_sha256": "3c4629a17273f92b199f5657d9b081dbd5bc59ecfc405093fab2daf2bbd01113"}]}
]
```

A profile's manifest is `manifest` with only `version` replaced. Clients rebuild it and recompute NStack's sorted-key digest; a mismatch rejects the package. `3c4629a1…` is the released 60-table v1, frozen in `tools/app-schema-baselines/`. Content without the version digests to `552fb259…`.

## Resolution

From the exact installation status `(installed, manifest_version, manifest_sha256)`:

1. If it equals a profile, the workspace is current with that profile.
2. Otherwise, if it equals an `install_from` entry (not installed is `0`/`null`), the owner may review that profile. The preview's `expected_version`/`expected_sha256` must equal that entry before the review is saved.
3. Otherwise fail closed. If the installed version is at or above the highest profile, the app is outdated; otherwise this build has no safe upgrade. Never downgrade, never install over an unknown base, never trust a server-supplied manifest.

The selected profile is used for:

- the preview manifest, the owner's approval body and its expected base;
- local mode evidence (`manifest_version`, `manifest_sha256`) written only after exact attachment;
- every App Data request's `x-nstack-app-data-manifest-version` header;
- runtime/discovery installed checks (installed must equal evidence must equal a profile);
- agent binding `manifestVersion`/`manifestSha256` and capability/read-profile checks.

Two devices' identical approvals of the same profile replay rather than install twice. A changed base yields `installation_conflict` (409); the saved review is held and a new review is required.

## Limits

- Only the workspace owner or a manager can approve, in the app, on **Manage Workspace > NStack Schema** (Inbox v3 and Chief of Staff v4 share that one screen; the Inbox and Chief of Staff screens only link to it). It verifies the exact base and bundled digest and fails closed otherwise. Members see that the owner must review the update; cached work and queued writes are preserved.
- Released exact-pin clients (60-table v1) show an update requirement after their owner upgrades to v2. NStack still serves their read profile, but their own checks stop writes. No rows, history, grants, private objects or queued requests are reset.
- The proposal action contract is unaffected; `contract_version` in Inbox records is independent of the installed manifest version.
- Hosts that pin a manifest version (cloud runtime configuration, Autopilot bindings) must accept the workspace's selected profile, currently `(1, 27e26450…)` or `(2, fedf80bf…)`.

## Release snapshots

Every shipped build carries exactly one of these artifact files (SHA-256 of `ambulando-core-v1.json`):

| File SHA-256 | Content | Ship? |
| --- | --- | --- |
| `9907f950b00a08fbcdc1440f570bdc4cd9834431513a0e1b94ccd73b8d581faa` | released 60-table v1 `3c4629a1…`, no profiles (Android `9466edbf`, Mac before Inbox) | yes, for builds without Inbox |
| `db48820883d7ef8ed65ed80cdf16a049da5de63000625814be0326b4c497df65` | 67 tables, profiles v1 `27e26450…` / v2 `fedf80bf…` | yes, Inbox builds with profile resolution |
| `6aec94a443d066468ce0653a338b5496c98a924172170a69be2fbab12e34d8dc` | 67 tables at v1 `27e26450…`, no profiles (Android `078d75b1`) | never |

A build that bundles the profiled artifact must also contain the client's profile resolution; the artifact alone does not upgrade anything. Check a snapshot with `shasum -a 256` on the bundled file before signing.

## Changing the schema

Add the released artifact's manifest to `tools/app-schema-baselines/` before changing tables, then regenerate with `node tools/build-core-app-schema.mjs`; validate against NStack with `NSTACK_MANIFEST_VALIDATOR`. The generator rejects a released table whose shape changed and derives each base's next-version profile. Mirror the new artifact to every client and add the new pairs to their tests.

## NStack Schema screen (Android)

Manage Workspace > NStack Schema (`NStackSchemaPage`, core `NStackSchemaReader`/`NStackSchemaApproval`) is the one place to see and apply schema updates on a typed workspace.

- **Applied:** the installed version and checksum come from `capabilities`. NStack has no manifest-history read (`GET .../manifest` returns only the current approved manifest), so earlier versions are listed as approved because NStack installs only `version + 1`; their checksums are this build's record. Reusable backend gap: a history read of approved manifests would let every client show real approval records.
- **Pending:** a bundled profile whose base equals the installed version and checksum. Later profiles show "Approve the earlier update first". Unknown bases show "Not supported by this build" with `unsupported_base`, or `app_outdated` when the installed version is at or above the highest bundled one. Unreachable or refused checks show their code with Retry. Core (fresh-install) workspaces are shown read-only.
- **Approve:** re-reads the installation, requires the pending profile to still sit over it, stages over the exact base, compares the returned checksum, approves that version, then reads the installation back. Tower decides who may approve (`workspace.manage`).
- **Load pop-up:** a few seconds after the owner's workspace is in front, in the background, a pending update shows a pop-up (adds, keeps, permits) linking to the screen. "Remind me tomorrow" and opening the screen both snooze that exact pending checksum (1 and 7 days); a newer pending schema prompts again. It never blocks the app, and a failed check shows nothing (the screen names the reason).
