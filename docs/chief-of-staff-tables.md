# Chief of Staff topic index as NStack App Data tables

The topic index (topics, evidence, corrections, job status, coverage) outgrew one JSON File: `Chief of Staff.ontology.json` is capped at 4 MiB and a run failed with "Chief of Staff document exceeds 4 MiB limit." The index now has a table home that scales by row, written by the hourly job as per-row changes. Ambulando owns the schema; NStack supplies generic App Data v5. No NStack endpoint, table or type was added.

**Status:** the tables are the **only** storage of the topic index. The owner approves the manifest in Manage Workspace > NStack Schema; an operator runs the one-off migration for a cohort that already has index Files. Android and the scheduled pipeline never read or write an index File; when the tables are not ready they say so (below) and do not fall back. The assignment record stays a File: it is configuration, not index data.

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
| 5 | Topic keywords: column-only over v4 (same builder; frozen v4 in `tools/app-schema-baselines/`) | `088ba18c34087c594741212f2fc410a7da47decceb75d54f10b76b9ed7837abd` |

Chief of Staff is **v4 over Inbox v3**, never a combined v3: Inbox v3 may already be installed elsewhere, and a re-pinned v3 could not be proven safe. Approving v4 therefore also needs Inbox v3 approved first. The frozen Inbox v3 baseline lives in `tools/app-schema-baselines/` and the v4 builder refuses a baseline whose digest changed; every earlier table is byte-identical in v4 and `legacy_read_version` is unchanged, so clients that send no profile header read what they always read. The Inbox keeps resolving as current when v4 is installed (`TypedInboxPackage.resolve` accepts the known successor).

The package is validated with Tower's own `validateManifest`/`additive`/`digest` (`NSTACK_MANIFEST_VALIDATOR=<tower>/src/app-data/manifest.ts bun tools/build-typed-chief-of-staff-schema.mjs`). `--check` fails when the bundled artifact is stale; `--approval-package <dir>` writes the owner package.

## Topic keywords (manifest v5, column-only over v4)

The agent searches the index with words it chooses, so each topic carries the words someone would use when asking about it. v5 adds, and changes nothing else:

- `cos_topics.keywords_json` (text 2048, default `[]`): 4 to 10 lowercase words or short phrases as `[{"keyword","provenance":"agent_proposed"|"owner_corrected"}]`. The lossless copy also rides in `body_json.keywords`; the column exists so clients and the lookup CLI read it without parsing the body.
- `cos_topics.last_human_activity_at` (nullable timestamptz, indexed with `container_id`): the latest source time of a message the owner wrote under the topic; falls back to the evidence's created/ingest time when a source has no event time.
- `cos_topics.broader_topic_key` (nullable text, indexed): the parent topic's `topic_key`. `body_json.broader_topic_id` has always held that key, but row ids carry a cohort prefix (`<10 hex>.<key>`), so a query by id never matched a parent; this column is the prefix-free link.
- `cos_evidence.source_author_kind` (`human` | `agent` | `unknown`, default `unknown`): who wrote the source.
- `cos_corrections.kind` enum gains `add_keyword`, `remove_keyword`, `add_alias`, `remove_alias` (NStack allows an enum to widen; no old kind is removed).

Misspellings go in the existing `aliases`. Corrections always win: an owner-corrected keyword is never overwritten or removed by a regeneration or the weekly review. The pipeline writes the new columns only when v5 is installed (it works unchanged on v4), and `retag-topics` refuses to run before v5. Clients that do not know the columns ignore them.

### Tagging runs (one-off retag, weekly review, new topics)

The agent judges which words describe a topic; the CLI does everything else, so no model runs inside it. Three kinds of run share one flow (`scripts/chief-of-staff/tag-workflow.mjs`, pipeline `chief-of-staff-topic-tags.v1`):

- `tag-prepare --run ID --kind retag|review|new [--limit N]` returns the next batch after the run's cursor with what the agent needs per topic (name, kind, purpose, aliases, current and owner-corrected keywords, owner removals, up to six source titles) and the rules.
- `tag-apply --run ID --proposals FILE [--batch-digest D]` accepts `{schema: "ambulando.chief_of_staff.tag_proposals", topics: [{id, accurate, keywords, aliases_add, note}]}` only for the prepared batch, normalises (lowercase, 2 to 40 characters), enforces 4 to 10 keywords including the owner's, writes the changed rows, advances the cursor and writes the run summary into the job-status coverage (`coverage.tag_review`: run id, kind, topics reviewed, updated, unchanged, rejected, skipped, done). A run lives in the host's local index metadata, so a stopped run resumes at its cursor; a retag that repeats the same batch changes nothing.
- `retag` tags every topic that has no keywords, once. `review` rechecks all topics (keep accurate words, drop noisy ones, add missing ones). `new` tags up to one batch of untagged topics at the end of every hourly run (pipeline revision 4); a failed first tagging is recorded as tried so the hourly run does not repeat it.
- Corrections always win. An agent's list is stored pre-correction (`keywords`, each `agent_proposed`); owner `add_keyword`/`remove_keyword`/`add_alias`/`remove_alias` corrections replay on top at every publication (`owner_corrected`), and a removal is kept (`removed_keywords`, `removed_aliases`) so the agent cannot propose it back. Android replays the same kinds.
- Before v5 is installed the hourly and weekly runs do nothing and the retag refuses (`keywords_not_installed`); after, the first batch also backfills the derived facts for every topic.

Derived facts (no judgement): each evidence link records `source_author_kind` from the local source index: `human` for the owner and members the workspace lists as people, `agent` for the assigned agent and listed agents, `unknown` when the source has no author on record (threads, documents, files and most tasks; roughly 450 of 2,000 tasks have one). `source_author_owner` in the link body marks the owner's own writing. `last_human_activity_at` is the newest owner-authored active link's event time, then its first-ingest time, then the link's update time; a topic with no owner-authored source has none. `channel_name` is now filled from the source index.

Manager commands (all `bun scripts/chief-of-staff/cli.mjs <command> --workspace W --owner OWNER --app APP --agent AGENT --tower URL`):

- `retag-topics [--run ID] [--batch-size 20] [--no-start]` checks that v5 is installed, upserts one disabled Autopilot scheduled job for the retag and starts it; `retag-topics --status --run ID` reads the run's progress from this host. Run it only after the owner approves v5.
- `reconcile-tag-review` registers or updates the weekly review: Sunday 02:00 Australia/Perth (`0 2 * * 0`), idempotent, bound to the assigned agent, disabled with the assignment. Its job name never starts with the hourly job's, so the hourly reconcile leaves it alone.
- `correct --kind add_keyword --topic ID --keyword WORD --by NPUB` (and `remove_keyword`, `add_alias --alias`, `remove_alias`).

## Approval (owner, in the app)

Approval happens on Manage Workspace > NStack Schema (see docs/app-schema-installation-profiles.md); the Chief of Staff screen (topics) shows a card that links there. The card shows "The topic index needs a one-time update" when the workspace's installed manifest is exactly the bundled base, Inbox v3 (`45e24eef…`). Only the workspace owner sees "Review the update"; every other member is told the owner must review. The review dialog shows the added tables, the unchanged ones, the owner and Chief of Staff permissions and the exact version 4 digest. One explicit tap runs `TypedChiefOfStaffApproval`, the same staged-then-approve flow as the Inbox v3 approval:

1. read `capabilities` and require the installed manifest to be exactly the bundled base (version 3, pinned digest); any other base fails closed with `base_mismatch` before anything is sent;
2. `PUT /api/v5/workspaces/{workspace}/apps/{app}/manifest` with `expected_manifest_version: 3` and the bundled manifest, and require Tower's returned checksum to equal the bundled digest;
3. `POST …/manifest/approve` for that version, again requiring the same checksum;
4. read the installation back; the screen reports Ready only when every table is active and verified.

The client routes are admitted only for that workspace's and that application's `manifest` and `manifest/approve` paths. Tower still enforces `workspace.manage`; a staged version is immutable, so approval cannot bind to different content. If the workspace is still on Inbox v2, approve the Inbox update first (Inbox screen); this screen offers nothing over an unknown base. The command-line package under `tmp/docs/handoffs/cos-owner-approval/` (`tools/build-typed-chief-of-staff-schema.mjs --approval-package`) remains an equivalent owner path.

## Runtime rule: tables only, no Files fallback

Both runtimes serve the index from the tables or say why they cannot.

**Pipeline (`scripts/chief-of-staff`).** `requireCohortTables` runs once per run and needs both:

1. the installed manifest is exactly the reviewed v4 (version and digest) and every table is active and verified (capability check, profile header);
2. this cohort's `cos_job_status` row is absent (a new cohort starts empty) or `storage_phase = active`.

A cohort whose row is still `files`/`imported` fails with `not_cut_over`; a cohort with no row but a legacy ontology File that was never imported fails with `legacy_index_not_imported`; both mean the migration is unfinished, never "rebuild over it". Not installed, `manifest_not_approved` and `tables_unverified` are owner actions (not retryable); a transient capability failure is `storage_unavailable` (retryable). With no App Data transport the run fails `tables_unavailable`. The old `CHIEF_OF_STAFF_TABLES=off` switch is gone. `setup-cohort` creates only the cohort channel (the container policy anchor): no index File is created, and a reassignment no longer copies the previous epoch's corrections from a File (the new agent cannot read the previous cohort's rows anyway).

Writes: batches of at most 100 operations with per-row CAS (`expected_row_version`, deterministic `client_mutation_id`, so a lost answer replays the receipt). Only rows whose content hash changed are sent, so a run with no new activity writes no topic or evidence row, only the job-status row. A CAS conflict aborts as `concurrent_change` and the next run retries; status publication retries itself.

**Android (`ChiefOfStaffTables.read`).** The screen reads by keyset query and shows one of: the index; "Assigned · Job setup pending" (no status row yet); or **Topic index unavailable** with a reason and Retry: `NEEDS_APPROVAL` (owner approves in NStack Schema; owner sees the review link, others are told who must approve), `NOT_INSTALLED`, `UNSUPPORTED` (this app version cannot read the workspace's data model), `NOT_MIGRATED` (`storage_phase` is not `active`) or `UNAVAILABLE` (offline or server refused; the server code is shown). No File is read in any of these states, so an older snapshot can never pass as current.

## One-off migration (operator; not a runtime path)

`scripts/chief-of-staff/importer.mjs` is the only code that reads the legacy Files, and `cli.mjs` exposes it as commands. Nothing in the scheduled pipeline or an app imports it. All commands: `bun scripts/chief-of-staff/cli.mjs <command> --workspace W --owner OWNER_NPUB --app APP_NPUB --agent AGENT_NPUB --tower URL` (broker signing).

- `storage-status`: read-only; whether this cohort's tables can serve a run and why not.
- `import-tables [--refresh]`: reads the Files and inserts missing rows (existing rows win; `--refresh` also updates changed rows while the Files are still authoritative). Verifies the rows read back equal the Files, sets `storage_phase = imported`. Idempotent.
- `cutover-tables --accept-frozen-files-snapshot`: refresh, verify, require the Files unchanged since, set `active` and write a `storage.mode = "tables"` marker into the job-status File so an old installed client that still reads Files knows the index moved. Old installed clients keep showing the last Files snapshot (needs the owner's explicit acceptance, hence the flag). Run it while the hourly job is idle.
- There is no `rollback-tables`: no runtime reads Files any more, so restoring them would leave nothing able to use them. The Files are a frozen backup.

## Pipeline failures

`cli.mjs` printed failures to stderr while the pipeline worker parses stdout, so failures became unstructured. A failed command now prints `{"ok":false,"error","code","retryable"[, "retryAfterMs"]}` on stdout (message also on stderr) and exits non-zero. The installed v3 pipeline prompts already return stdout as the callback result, so this takes effect without a new pipeline version.

## Android

`readChiefOfStaffCohort(tablesPackage = …)` reads by keyset query (`POST tables/{t}/query`, 200 rows per page ordered by `changed_at`, filtered to the cohort channel), not snapshot sync (10,000-row / 8 MB ceiling), assembles the documents the parser, correction replay and UI work with. The cohort channel's exact owner + agent grants are verified before and after each read. Corrections append as `cos_corrections` rows (insert-only, idempotent by id). The status card shows "Private: you and your Chief of Staff" to the owner and agent only. Fixture `scripts/chief-of-staff/fixtures/table-rows.v1.json` is written by the Node code and read by the Kotlin test, so the two implementations cannot drift apart silently (`UPDATE_FIXTURES=1 bun test scripts/chief-of-staff` regenerates it).

## Limits and platform gaps

- Reads are full pages each time (no delta cache yet); a very large index costs one request per 200 rows. A `changed_at` delta cache is the next step. The agent reads all tables once per phase of a run, paced by the broker (1 request/second).
- Mac, iPhone and web still read the legacy Files snapshot until they are moved to the tables (recorded on the task; no parity claimed, and the Files snapshot stops updating once a cohort is migrated).
- The denial of another workspace member is covered by the Tower container-policy fixtures and the in-repo App Data fake, not probed live.
