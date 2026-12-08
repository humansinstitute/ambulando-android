# Chief of Staff topic index as NStack App Data tables

The topic index (topics, evidence, corrections, job status, coverage) outgrew one JSON File: `Chief of Staff.ontology.json` is capped at 4 MiB and a run failed with "Chief of Staff document exceeds 4 MiB limit." The index now has a table home that scales by row, written by the hourly job as per-row changes. Ambulando owns the schema; NStack supplies generic App Data v5. No NStack endpoint, table or type was added.

**Status:** the owner approves the manifest in the Android app (Chief of Staff screen); an operator then imports and switches a cohort. Source until a release carries it and the owner approves. Until then every client and the pipeline behave exactly as before.

## Access

The index is personal: the workspace owner and the assigned Chief of Staff can read it, nobody else. Channels are metadata on evidence, never topics and never a scoping boundary.

Rows use App Data `container` policy anchored to the existing owner + assigned-agent **ontology cohort channel** (`ambulando.chief_of_staff.ontology`, exact direct grants: owner and agent, zero groups). Two manifest verbs alias registered channel permissions: `ambulando.cos_read` = `file.read`, `ambulando.cos_write` = `file.write`. Access therefore equals that channel's grants for the assignment epoch; a reassigned agent never reads the next epoch's rows, and a channel that was a source gains nothing. `owner_only` cannot express "agent writes, owner reads", and an app-owned grants table (`owner_or_grant`) would duplicate the decision the cohort channel already makes.

Clients still verify the cohort's exact grants (`CohortLoadResult.Restricted`) before every read. Rows carry `cohort_id` and `epoch`; row ids carry the cohort too (`<10 hex of sha256(cohort id)>.<logical id>`) because row ids are global per table.

Not claimed: encryption. App Data v5 is server-readable (`encryption.mode: none`, as the File was), so the NStack operator can read topic text. The label is "Private: you and your Chief of Staff" (access control), beside the existing "encryption deferred" statement. Owner and agent both hold `file.write`, so the owner could write extraction rows, as with the File today.

## Tables

All are `container`, columns `cohort_id`, `epoch`, row bounds enforced on the client (a field over its bound is a structured `row_too_large`, never truncated).

| Table | Profile | Holds |
| --- | --- | --- |
| `cos_topics` | MR | `topic_key`, name, kind, aliases, description, archived, source_origin, `merged_into` (replaces `topic_redirects`), `body_json` (every organisation field and any unknown additive field), `raw_json` (sparse pre-correction record), `visible`, `content_sha256`, `changed_at` (server time, indexed) |
| `cos_evidence` | MR | `evidence_key`, `topic_key` (no foreign key: merges and replay reference stale ids), source type, record id, channel id/name (metadata), thread, title, explanation, `score_bp`, status, pinned, `body_json` (revisions, event/edit/ingest times, history), `raw_json`, `visible`; unique per `(container, topic, source type, record)` |
| `cos_corrections` | IH, append-only | one row per correction (kind, topic, payload, author, time) |
| `cos_job_status` | MR | one row per cohort (`<cohort>.current`): schedule fields, counts, `snapshot_revision`, **`storage_phase`** (`files` / `imported` / `active`) |
| `cos_coverage` | MR | coverage summary and chunked `unsupported_inputs` rows, so one long list never reaches a row cap again |

Rows are a lossless projection of the ontology document (`scripts/chief-of-staff/tables.mjs`): the merge and correction-replay logic is shared with the File path, unknown fields survive, absent fields stay absent, and NStack's timestamp normalisation never alters what a record said. Rows pruned by a source revocation, deletion or correction stay as content-free rows (`visible: false`), so ids are never reused and revoked text does not remain in a row.

## Manifest chain

NStack installs only `expected_version + 1` and never reuses a version. The typed workspace runs the Deck manifest v2 (`a1372dc9…`).

| Version | Manifest | Digest |
| --- | --- | --- |
| 2 | installed Deck manifest | `a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf` |
| 3 | Personal Inbox tables (`tools/build-typed-inbox-schema.mjs`) | `45e24eefaab6f24fc589305d70531112219c2b22a18248d0bbec7d05f65900ab` |
| 4 | Chief of Staff tables (`tools/build-typed-chief-of-staff-schema.mjs`) | `68a182d539eebf124b346edcf2c269afe5c083d63c6e982bd5ed6177f9809ea5` |

Chief of Staff is **v4 over Inbox v3**, never a combined v3: Inbox v3 may already be installed elsewhere, and a re-pinned v3 could not be proven safe. Approving v4 therefore also needs Inbox v3 approved first. The frozen Inbox v3 baseline lives in `tools/app-schema-baselines/` and the v4 builder refuses a baseline whose digest changed; every earlier table is byte-identical in v4 and `legacy_read_version` is unchanged, so clients that send no profile header read what they always read. The Inbox keeps resolving as current when v4 is installed (`TypedInboxPackage.resolve` accepts the known successor).

The package is validated with Tower's own `validateManifest`/`additive`/`digest` (`NSTACK_MANIFEST_VALIDATOR=<tower>/src/app-data/manifest.ts bun tools/build-typed-chief-of-staff-schema.mjs`). `--check` fails when the bundled artifact is stale; `--approval-package <dir>` writes the owner package.

## Approval (owner, in the app)

Approval happens on Manage Workspace > NStack Schema (see docs/app-schema-installation-profiles.md); the Chief of Staff screen (topics) shows a card that links there. The card shows "The topic index needs a one-time update" when the workspace's installed manifest is exactly the bundled base, Inbox v3 (`45e24eef…`). Only the workspace owner sees "Review the update"; every other member is told the owner must review. The review dialog shows the added tables, the unchanged ones, the owner and Chief of Staff permissions and the exact version 4 digest. One explicit tap runs `TypedChiefOfStaffApproval`, the same staged-then-approve flow as the Inbox v3 approval:

1. read `capabilities` and require the installed manifest to be exactly the bundled base (version 3, pinned digest); any other base fails closed with `base_mismatch` before anything is sent;
2. `PUT /api/v5/workspaces/{workspace}/apps/{app}/manifest` with `expected_manifest_version: 3` and the bundled manifest, and require Tower's returned checksum to equal the bundled digest;
3. `POST …/manifest/approve` for that version, again requiring the same checksum;
4. read the installation back; the screen reports Ready only when every table is active and verified.

The client routes are admitted only for that workspace's and that application's `manifest` and `manifest/approve` paths. Tower still enforces `workspace.manage`; a staged version is immutable, so approval cannot bind to different content. If the workspace is still on Inbox v2, approve the Inbox update first (Inbox screen); this screen offers nothing over an unknown base. The command-line package under `tmp/docs/handoffs/cos-owner-approval/` (`tools/build-typed-chief-of-staff-schema.mjs --approval-package`) remains an equivalent owner path.

## Gates (nothing changes until every one is passed deliberately)

The pipeline (`scripts/chief-of-staff`) uses tables only when **all** hold:

1. The installed manifest is exactly the reviewed v4 (version and digest) and every table is active and verified (capability check, selected profile header).
2. This cohort's `cos_job_status` row has `storage_phase = active`. Only the explicit `cutover-tables` command sets it. A normal run can never flip it.

Android applies the same two gates (`ChiefOfStaffTables.read`); without both it reads the Files as before. After a cutover:

- The last job-status File version carries `storage.mode = "tables"`. A run or an Android load that cannot confirm the tables **fails** (retryable, structured) instead of reading or writing the frozen Files.
- Installed clients without table support keep showing the last Files snapshot. **This needs the owner's explicit acceptance** and has not been given; `cutover-tables` refuses without `--accept-frozen-files-snapshot`.

## Operator runbook (after approval; none of this has been run live)

All commands: `bun scripts/chief-of-staff/cli.mjs <command> --workspace W --owner OWNER_NPUB --app APP_NPUB --agent AGENT_NPUB --tower URL` (broker signing).

- `storage-status`: which storage this cohort uses and why (read-only).
- `import-tables [--refresh]`: reads the Files and inserts missing rows (existing rows win; `--refresh` also updates changed rows while the Files are still authoritative). Verifies the rows read back equal the Files, sets `imported`. Idempotent; the Files are only read.
- `cutover-tables --accept-frozen-files-snapshot`: refresh, verify, require the Files unchanged since, set `active`, write the marker into the job-status File. Run it while the hourly job is idle.
- `rollback-tables`: writes everything the tables hold back into the Files (fails, changing nothing, if it no longer fits 4 MiB), clears the marker, returns to `imported`.
- `CHIEF_OF_STAFF_TABLES=off` disables the table transport for a process.

Writes are batches of at most 100 operations with per-row CAS (`expected_row_version`, deterministic `client_mutation_id`, so a lost answer replays the receipt). Only rows whose content hash changed are sent. A CAS conflict aborts as `concurrent_change` and the next run retries.

## Pipeline failures

`cli.mjs` printed failures to stderr while the pipeline worker parses stdout, so failures became unstructured. A failed command now prints `{"ok":false,"error","code","retryable"[, "retryAfterMs"]}` on stdout (message also on stderr) and exits non-zero. The installed v3 pipeline prompts already return stdout as the callback result, so this takes effect without a new pipeline version.

## Android

`readChiefOfStaffCohort(tablesPackage = …)` reads by keyset query (`POST tables/{t}/query`, 200 rows per page ordered by `changed_at`, filtered to the cohort channel), not snapshot sync (10,000-row / 8 MB ceiling), assembles the same documents the Files hold and reuses the parser, correction replay and UI. Corrections append as `cos_corrections` rows (insert-only, idempotent by id). The status card shows "Private: you and your Chief of Staff" to the owner and agent only. Fixture `scripts/chief-of-staff/fixtures/table-rows.v1.json` is written by the Node code and read by the Kotlin test, so the two implementations cannot drift apart silently (`UPDATE_FIXTURES=1 bun test scripts/chief-of-staff` regenerates it).

## Limits and platform gaps

- Reads are full pages each time (no delta cache yet); a very large index costs one request per 200 rows. A `changed_at` delta cache is the next step. The agent reads all tables once per phase of a run, paced by the broker (1 request/second).
- Mac, iPhone and web do not read the tables yet and keep showing the Files snapshot after a cutover (recorded on the task; no parity claimed).
- The denial of another workspace member is covered by the Tower container-policy fixtures, not probed live (one broker identity exists).
- Nothing has been installed or approved on any live instance.
