# Personal daily briefing v1

Ambulando owns this format. NStack supplies existing channel ACLs, private storage and immutable File versions;
no backend enum, table, catalogue or endpoint is added. Android and Swift consume the same bytes.

## Canonical record

One non-DM channel carries metadata:

```json
{"system_key":"ambulando.briefings","briefing":{"schema_version":1,"owner_npub":"<human npub>","author_npub":"<agent npub>"}}
```

Verify grants against current workspace members before reading or publishing. Exactly the owner identity and the
named author identity may hold direct actor grants; groups and additional principals are refused. The supported response alias `principal_type:person` is accepted
only with `stored_principal_type:actor`, retaining the exact principal actor ID. Validate the explicit `permissions` array, not the derived `access_level` label (a valid bundle may be labelled `custom`).
Both identities require `channel.read`, `file.read` and `file.write`; the owner additionally requires `channel.manage`
and `channel.grants.manage`. Missing/empty/incomplete permissions fail closed even with a `manage` label.
Require one unambiguous member per npub, distinct actor IDs, exactly one direct grant per identity and consistent
principal IDs/npubs. Reject partial/paginated ACL envelopes before reading Files. Metadata is discovery, never authority. Member kind labels are not authority; verify exact owner/author npubs
and membership. The helper binds owner to verified workspace owner and author to current broker bot. Reject duplicate matching
channels or Files, incomplete discovery and unreadable grants. Never discover/read self-DM or Notes to Self content.
Do not change Goals grants. Administrators/storage operators retain the backend's existing authority.

One File in that channel uses MIME `application/vnd.ambulando.briefing+json`, metadata
`{"briefing":{"schema_version":1,"owner_npub":"<human npub>","author_npub":"<agent npub>"}}` and content:

```json
{
  "schema": "ambulando.briefing",
  "schema_version": 1,
  "workspace_id": "11111111-1111-4111-8111-111111111111",
  "owner_npub": "<human npub>",
  "author_npub": "<agent npub>",
  "timezone": "Australia/Perth",
  "entries": {
    "2026-11-27": {
      "generated_at": "2026-11-26T21:30:00Z",
      "paragraphs": ["One short paragraph.", "An optional second paragraph."],
      "links": [{"type":"task","record_id":"22222222-2222-4222-8222-222222222222","label":"Underlying task"}],
      "coverage_note": "Optional explanation of unavailable or incomplete sources."
    }
  }
}
```

`links` is required (may be empty); type is `task`, `thread`, `doc` or `file`. Optional `channel_id` is a UUID;
thread links require it. The publisher requires known `channel_id` on every source link so it can exclude Notes to Self before reading
the target. Historical readers allow it to be omitted except on threads. Labels are plain text, 1–160 characters. Max 20 links. Paragraphs are plain text, 1–2,
each nonblank and at most 4000 characters; no HTML execution. Coverage note is optional, at most 1000 characters.
Dates are canonical ISO calendar dates. `generated_at` is an RFC3339 instant with explicit offset and its Perth
calendar date must equal the entry key. Future-dated publication is refused. Body max 4 MiB, 3660 dated entries;
reaching the bound is an explicit maintenance issue, never silent history trimming. Unknown fields are retained
by writers. Invalid/unsupported bytes are never partially shown or rewritten.

## Publication and retry

The helper `scripts/briefing.mjs` uses Autopilot's capability broker signer, never raw keys. `discover` is read-only;
`setup --scope <uuid>` explicitly provisions a dedicated channel and empty File once. It rechecks discovery before
creating and verifies grants and exact bytes afterwards. Generic channel/File creation is not an atomic singleton:
after an uncertain setup outcome reconcile discovery; do not automatically rerun creation. Only the manager provisions.
A scheduler uses the preprovisioned canonical File and never runs setup.

`publish --entry <ignored-json-path> --date YYYY-MM-DD` inserts only today's Perth date. If that day exists with
identical entry JSON, return success without another version; different content is a conflict. Upload private bytes,
POST `/files/:id/versions` with `base_version_id`, reread on a stale-base response and merge only an absent date.
Preserve all previous entries and unknown fields. An uncertain POST is reconciled by reading current content before
any repeat; a different existing day is never overwritten. Confirm the acknowledged immutable version bytes against
the submitted SHA-256 and report File/version IDs. Current File readback must still contain the exact entry.

Read the current File's `current_version_id` and `object.storage_object` size/hash, then its exact version object;
this avoids dependence on bounded history listings after 200 mornings. Check workspace, channel, MIME, metadata,
body owner/author and exact-byte digest. ACL is checked again around publication; generic ACLs are authoritative.

## Home and responsibility

Use the fixed Perth date, independent of device timezone. Show the selected saved day and its narrative as plain
paragraphs. Keep author, generated time, source links and coverage notes in the saved record. The stepper stops at today. Before 05:30 an absent today entry is pending; after 05:30 it is unavailable.
Previous entries remain explicitly dated, never relabelled today. Failed refresh is unavailable, never an empty
success. Historical paragraphs describe that day's saved analysis; current goal facts are not substituted.

Rick writes a short chief-of-staff overview from authorized current chats/tasks/goals only: changes, saved-goal
progress, attention, gaps/stalled work and suggested focus. Mention coverage limitations. Do not read Notes to Self,
change tasks/goals, send hourly/evening messages or replace the separate 06:00 infographic. Rick owns scheduler and
publication review: `30 5 * * *`, timezone `Australia/Perth`, exact authorized workspace/channel/thread. A configured
schedule or passing unit test is not a real publication; first authenticated publication/readback is required.

Web and iPhone parity are separately tracked; this document does not imply their implementation or installation.

Foreground reads retain only an in-memory canonical location. Subsequent record events compare that File/channel’s
local metadata before a targeted read; unrelated uploads do not rescan scopes. Foreground resume and explicit refresh
rediscover safely. With no saved location, event-driven discovery is limited to once a minute. Existing central sync
continues to own SSE, cursor recovery and local record hydration. Android does not persist briefing prose offline;
failed reads show unavailable and do not present remembered text as current.

A missing today entry does not remove history. Home starts at today's Perth date and offers the latest previous
saved entry, with its original date, after a successful read. Previous/next day controls remain available.
A failed access/hash/network check hides all prose and shows an error; it must not fall back to unverified cached
history. The writer and each client need the same explicit-permission validation; repairing the scheduled helper
alone cannot repair an installed reader that rejects `custom` grants.

## Bounded source collection

`scripts/briefing-collector.mjs` consumes the existing Autopilot heartbeat record-sync cache through a **read-only**
SQLite connection. The existing heartbeat remains its only writer. It verifies the current broker's exact
Tower/workspace/app/bot partition, certified snapshot and handover, complete task/comment/thread/message families,
pending acknowledgements and the supported `readCacheAuthority` classification. Canonical deleted partitions are
distinct from unavailable authority. Explicit lost partitions are excluded from every payload query.

The plan selects unfinished tasks (`new`, `ready`, `in_progress`, `review`, `blocked`, `backlog`) regardless of age,
tasks changed since the fixed cutoff, recent threads and selected tasks' linked discussions. Old finished/archived
tasks and unrelated old threads are outside this plan. Channel metadata excludes Notes to Self before reading
any source body. A missing channel is a coverage error. Index pages use keyset continuations, not directory walks.
The full task descriptions, comments and nonfork message bodies come from certified payload rows, with no excerpt
truncation or per-record network fan-out. Forked discussions use the current server's effective transcript route;
ancestor ownership and inherited/read-only markers are retained and checked. Cross-channel lineage is refused.

Run from the repository with an ignored, untracked journal path:

```sh
bun scripts/briefing-collector.mjs --workspace "$WORKSPACE" --cache "$HEARTBEAT_CACHE" \
  --state "$IGNORED_JOURNAL" --since "$FIXED_SOURCE_CUTOFF" --max-requests 100
```

`--max-requests` bounds source page operations (including local reads), defaults to 20 and cannot exceed 100.
The same command resumes the exact day/cutoff/plan/authority/checkpoint. Each successful page and continuation is
saved together by atomic rename after file sync. A terminal page survives interruption before its final revision
check. Process locks reject concurrent readers of the same journal; only a demonstrably dead PID is recovered.
Ambiguous locks require inspection. Journals never write the heartbeat cache or its review-continuation tables.
Each page is at most 1 MiB, a single snapshot body at most 900,000 bytes, and the journal at most 64 MiB. Oversized,
saturated, duplicate or cross-boundary data fails explicitly; no source text is shortened to pass a bound.

On the first broker/source rate limit, collection stops immediately and persists `retryAfterMs` as a not-before
time. Resume only after that delay. A permanent denial remains blocked across restarts; there is no request cascade.
A changed cache authority/checkpoint or plan requires a new journal and an explicit interrupted-coverage report;
keep prior evidence. A newly refreshed sync is a new checkpoint, not permission to reuse old completion receipts.
The scheduler should obtain a current certified checkpoint through the existing sync owner, then keep that
checkpoint pinned during collection. A retained certificate alone does not establish current source authority.
At the start of each daily run invoke the supported Autopilot `clis/heartbeat-wake.ts` once, with the same
`--cache-dir`, explicit workspace, `--max-pages 10 --max-time-ms 45000` and an ignored `--output` receipt.
Its existing writer lease prevents concurrent writers. A busy lease, incomplete refresh, unavailable authority,
error or first rate limit defers the attempt with saved progress; no directory fallback or publication. Pin only
after `syncComplete:true` and `certifiedBoundary:true`. Do not refresh while that collector checkpoint is pinned.

The CLI exits 2 for bounded/incomplete collection, 1 for an invocation/index error and 0 only when selected sources
are collected. Its receipt always says `narrativeReviewed:false` and `publicationReady:false`: body download is
separate from human/agent inspection and private publication. Inspect all selected full bodies and resolve relevant
links before writing. Certification and full cached payloads do not establish current semantic state. For every
task/thread selected to support the narrative, verify its channel and read the full **current live** task/comments
or effective discussion, with complete pagination and source revision checks. Keep that claim-review plan small
and bounded; cached metadata selects leads and cannot substitute for this live verification. Stop on the first
denial/rate limit and leave the affected claim unsupported. Saved Goals need the current actor-authorized Ambulando Goals reader (`native-ip/scripts/goals.mjs`
`list`/`show`, with workspace/Tower/channel binding); legacy File rows do not prove current native-v1 Goals coverage.
Missing goals, linked Docs/Files or source discussions remain explicit coverage gaps. A failed/partial collection
must not invoke the writer or produce an apparently complete private briefing. The scheduled agent reviews evidence
and only then uses the existing today-only writer, exact private canonical File and immutable-version readback.
Keep the existing 05:30/06:00 schedules; changing a prompt is not publication verification.

Validation: `bun test ./scripts/briefing-index.test.mjs ./scripts/briefing-collector.test.mjs ./scripts/briefing.test.mjs`.
The SQLite integration test imports the installed supported Autopilot authority classifier via `AUTOPILOT_REPO`
(default `~/code/wm/autopilot`); it creates and removes only its own disposable cache fixture.
