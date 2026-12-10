import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import * as M from './model.mjs';

/**
 * The Chief of Staff topic index as NStack App Data tables (docs/chief-of-staff-tables.md).
 *
 * Rows live in the owner + assigned-agent cohort channel (container policy), so access equals that channel's grants. The agent
 * is the only writer of cos_topics / cos_evidence / cos_coverage / cos_job_status; owner and agent both append cos_corrections.
 * Row content is a lossless projection of the documents in model.mjs: `rowsToOntology(ontologyToRows(doc))` reproduces the
 * topics, evidence, redirects and correction replay seed exactly, so the merge and correction logic is shared with the File path.
 */
export const TABLES = ['cos_topics', 'cos_evidence', 'cos_corrections', 'cos_job_status', 'cos_coverage'];
export const PROFILE_HEADER = 'x-nstack-app-data-manifest-version';
export const STORAGE_PHASES = ['files', 'imported', 'active'];
const ARTIFACT_URL = new URL('../../core/src/main/resources/app-schema/ambulando-typed-chief-of-staff-v1.json', import.meta.url);
const MAX_ROW_BYTES = 200 * 1024;
const PAGE = 200;
const BATCH = 100;

/** Version 5 first carries the topic keyword columns; the pipeline keeps working on the installed version 4 until the owner approves it. */
export const KEYWORD_PROFILE_VERSION = 5;

/** Every reviewed profile bundled with this checkout, oldest first: the only manifests this code will ever write rows for. */
export function loadProfiles(artifactPath = fileURLToPath(ARTIFACT_URL)) {
  const artifact = JSON.parse(readFileSync(artifactPath, 'utf8'));
  const profiles = (artifact.profiles ?? []).map((p) => ({ version: p.manifest_version, sha256: p.manifest_sha256, base: p.install_from[0], manifest: p.manifest, tables: artifact.tables }));
  if (!profiles.length || new Set(profiles.map((p) => p.version)).size !== profiles.length) throw new Error('Chief of Staff table profile is missing or ambiguous.');
  return profiles.sort((a, b) => a.version - b.version);
}

/** The newest bundled profile (what a fully approved workspace runs). */
export function loadProfile(artifactPath = fileURLToPath(ARTIFACT_URL)) {
  return loadProfiles(artifactPath).at(-1);
}

export class TableError extends Error {
  constructor(code, message, extra = {}) {
    super(message || code);
    this.name = 'CosTableError';
    this.code = code;
    Object.assign(this, extra);
  }
}

const hash = (value) => M.sha256Hex(Buffer.from(M.canonicalJson(value)));
const cohortPrefix = (cohortId) => M.sha256Hex(Buffer.from(cohortId)).slice(0, 10);
const ROW_ID_RE = /^[A-Za-z0-9._:-]{1,128}$/;

/** Row ids are global per table, so they carry the cohort: the same topic id in two assignment epochs never collides. */
export function rowId(cohortId, logicalId) {
  const id = `${cohortPrefix(cohortId)}.${logicalId}`;
  if (!ROW_ID_RE.test(id)) throw new TableError('unsafe_row_id', `Row id for ${String(logicalId).slice(0, 40)} is not a safe NStack key.`);
  return id;
}

const isoOrNull = (value) => (M.isIso(value) ? value : null);
const clampText = (value, max, what) => {
  const text = value === null || value === undefined ? '' : String(value);
  if (text.length > max) throw new TableError('row_too_large', `${what} exceeds ${max} characters.`, { field: what });
  return text;
};
const json = (value, max, what) => clampText(JSON.stringify(value), max, what);

function checkBytes(row, what) {
  if (Buffer.byteLength(JSON.stringify(row)) > MAX_ROW_BYTES) throw new TableError('row_too_large', `${what} exceeds the row size bound.`, { field: what });
}

const V5_DEFAULTS_ROW_TOPIC = { keywords_json: '[]', last_human_activity_at: null, broader_topic_key: null };
export const AUTHOR_KINDS = new Set(['human', 'agent', 'unknown']);
const TOPIC_COLUMNS = new Set(['id', 'name', 'kind', 'aliases', 'description', 'archived', 'source_origin', 'updated_at']);
const EVIDENCE_COLUMNS = new Set(['id', 'topic_id', 'source_type', 'record_id', 'channel_id', 'channel_name', 'thread_id', 'source_title', 'explanation', 'score', 'status', 'pinned', 'updated_at']);

/** Fields outside the columns, plus a note of which column fields the record never had, so a round trip adds nothing. */
function rest(record, columns, original = []) {
  const body = Object.fromEntries(Object.entries(record).filter(([k]) => !columns.has(k)));
  const absent = [...columns].filter((k) => k !== 'id' && !(k in record));
  // NStack normalises timestamps it stores; the exact text the document had travels in the body so a round trip is exact.
  const orig = Object.fromEntries(original.filter((k) => k in record).map((k) => [k, record[k]]));
  return { ...body, ...(absent.length ? { _absent: absent } : {}), ...(Object.keys(orig).length ? { _orig: orig } : {}) };
}

function restore(record, body) {
  const { _absent: absent = [], _orig: orig = {}, ...extra } = body;
  const out = { ...extra, ...record, ...orig };
  for (const key of absent) delete out[key];
  return out;
}

/** Everything but `changed_at` (server owned) and the hash itself: what the agent compares to skip unchanged rows. */
function withHash(data) {
  const { content_sha256: _ignored, ...core } = data;
  // Version 5 columns at their default hash as absent, so a row that has nothing to say there keeps the hash it had under version 4
  // and the first run after an upgrade rewrites only rows that really gained keywords, activity or an author kind.
  const hashed = Object.fromEntries(Object.entries(core).filter(([k, v]) => !(k in V5_DEFAULTS) || v !== V5_DEFAULTS[k]));
  return { ...core, content_sha256: hash(hashed) };
}
const V5_DEFAULTS = { keywords_json: '[]', last_human_activity_at: null, broader_topic_key: null, source_author_kind: 'unknown' };

export function topicRow(cohort, topic, { raw = null, visible = true, mergedInto = null } = {}) {
  const data = visible
    ? {
        topic_key: topic.id,
        name: clampText(topic.name, 512, 'topic name'),
        kind: clampText(topic.kind, 64, 'topic kind'),
        aliases_json: json(topic.aliases ?? [], 4096, 'topic aliases'),
        description: clampText(topic.description ?? '', 4096, 'topic description'),
        archived: Boolean(topic.archived),
        source_origin: clampText(topic.source_origin || 'discovered', 32, 'topic source'),
        topic_updated_at: isoOrNull(topic.updated_at),
        // Version 5 columns derive from the lossless body copy; a version 4 install simply never receives them.
        keywords_json: json(topic.keywords ?? [], 2048, 'topic keywords'),
        last_human_activity_at: isoOrNull(topic.last_human_activity_at),
        broader_topic_key: topic.broader_topic_id ? clampText(topic.broader_topic_id, 128, 'broader topic') : null,
        body_json: json(rest(topic, TOPIC_COLUMNS, ['updated_at']), 24576, 'topic organisation'),
      }
    : {
        topic_key: topic.id,
        name: clampText(topic.name ?? topic.id, 512, 'topic name'),
        kind: clampText(topic.kind ?? 'redirect', 64, 'topic kind'),
        aliases_json: '[]',
        description: '',
        archived: false,
        source_origin: 'discovered',
        topic_updated_at: null,
        ...V5_DEFAULTS_ROW_TOPIC,
        body_json: '{}',
      };
  const row = {
    cohort_id: cohort.cohortId,
    epoch: cohort.epoch,
    ...data,
    visible,
    merged_into: mergedInto,
    raw_json: raw ? json(raw, 24576, 'topic replay record') : null,
  };
  checkBytes(row, `topic ${topic.id}`);
  return withHash(row);
}

export function evidenceRow(cohort, evidence, { raw = null, visible = true } = {}) {
  const row = {
    cohort_id: cohort.cohortId,
    epoch: cohort.epoch,
    evidence_key: evidence.id,
    topic_key: evidence.topic_id,
    source_type: evidence.source_type,
    record_id: clampText(evidence.record_id, 64, 'evidence record'),
    channel_id: evidence.channel_id ?? null,
    channel_name: evidence.channel_name ?? null,
    thread_id: evidence.thread_id ?? null,
    source_title: clampText(evidence.source_title ?? '', 512, 'evidence title'),
    explanation: clampText(evidence.explanation ?? '', 4096, 'evidence explanation'),
    score_bp: Math.max(0, Math.min(10000, Math.round((Number(evidence.score) || 0) * 10000))),
    status: evidence.status,
    pinned: Boolean(evidence.pinned),
    visible,
    evidence_updated_at: isoOrNull(evidence.updated_at),
    source_author_kind: AUTHOR_KINDS.has(evidence.source_author_kind) ? evidence.source_author_kind : 'unknown',
    body_json: visible ? json(rest(evidence, EVIDENCE_COLUMNS, ['updated_at']), 24576, 'evidence detail') : '{}',
    raw_json: raw ? json(raw, 24576, 'evidence replay record') : null,
  };
  checkBytes(row, `evidence ${evidence.id}`);
  return withHash(row);
}

/** A pruned row stays so ids are never reused, but carries no content: the source was revoked, deleted or corrected away. */
const prunedTopic = (row) => withHash({ ...row, name: row.topic_key, kind: 'redirect', aliases_json: '[]', description: '', archived: false, topic_updated_at: null, ...V5_DEFAULTS_ROW_TOPIC, body_json: '{}', raw_json: null, visible: false });
const prunedEvidence = (row) => withHash({ ...row, source_title: '', explanation: '', channel_name: null, score_bp: 0, status: 'deleted', pinned: false, evidence_updated_at: null, source_author_kind: 'unknown', body_json: '{}', raw_json: null, visible: false });

export function correctionRow(cohort, correction) {
  const { id, kind, topic_id: topicId, created_by_npub: author, created_at: at, ...fields } = correction;
  const payload = { ...fields, _orig: { created_at: at } };
  const row = {
    cohort_id: cohort.cohortId,
    epoch: cohort.epoch,
    correction_key: clampText(id, 128, 'correction id'),
    kind,
    topic_key: topicId ?? null,
    payload_json: json(payload, 24576, 'correction payload'),
    author_npub: author,
    authored_at: at,
  };
  checkBytes(row, `correction ${id}`);
  return row;
}

export function rowToCorrection(row) {
  const { _orig: orig = {}, ...payload } = JSON.parse(row.payload_json || '{}');
  return { id: row.correction_key, kind: row.kind, ...(row.topic_key ? { topic_id: row.topic_key } : {}), ...payload, created_by_npub: row.author_npub, created_at: orig.created_at ?? row.authored_at };
}

export function rowToTopic(row) {
  return restore({
    id: row.topic_key,
    name: row.name,
    kind: row.kind,
    aliases: JSON.parse(row.aliases_json || '[]'),
    description: row.description,
    archived: row.archived === true,
    source_origin: row.source_origin,
    ...(row.topic_updated_at ? { updated_at: row.topic_updated_at } : {}),
  }, JSON.parse(row.body_json || '{}'));
}

export function rowToEvidence(row) {
  return restore({
    id: row.evidence_key,
    topic_id: row.topic_key,
    source_type: row.source_type,
    record_id: row.record_id,
    channel_id: row.channel_id ?? null,
    ...(row.channel_name ? { channel_name: row.channel_name } : {}),
    thread_id: row.thread_id ?? null,
    source_title: row.source_title,
    explanation: row.explanation,
    score: row.score_bp / 10000,
    status: row.status,
    pinned: row.pinned === true,
    ...(row.evidence_updated_at ? { updated_at: row.evidence_updated_at } : {}),
  }, JSON.parse(row.body_json || '{}'));
}

const replayEvidenceKey = (e) => `${e.topic_id}::${e.source_type}::${e.record_id}`;

/**
 * An ontology document (as validateOntology accepts) to the rows that represent it. Visible topics/evidence are rows; the sparse
 * correction replay seed rides on the row it describes (`raw_json`) or in a non-visible row when the visible record is gone;
 * merge redirects are `merged_into` on the source topic's row.
 */
export function ontologyToRows(cohort, doc) {
  const topics = new Map();
  const evidence = new Map();
  const replayTopics = new Map((doc.correction_replay?.topics ?? []).map((t) => [t.id, t]));
  const replayEvidence = new Map((doc.correction_replay?.evidence ?? []).map((e) => [e.id, e]));
  const redirects = doc.topic_redirects ?? {};
  for (const t of doc.topics) {
    topics.set(t.id, topicRow(cohort, t, { raw: replayTopics.get(t.id) ?? null, mergedInto: redirects[t.id] ?? null }));
  }
  for (const [id, raw] of replayTopics) {
    if (!topics.has(id)) topics.set(id, topicRow(cohort, raw, { raw, visible: false, mergedInto: redirects[id] ?? null }));
  }
  for (const [id, target] of Object.entries(redirects)) {
    if (!topics.has(id)) topics.set(id, topicRow(cohort, { id, name: id, kind: 'redirect' }, { visible: false, mergedInto: target }));
  }
  for (const e of doc.evidence) evidence.set(e.id, evidenceRow(cohort, e, { raw: replayEvidence.get(e.id) ?? null }));
  for (const [id, raw] of replayEvidence) {
    if (!evidence.has(id)) evidence.set(id, evidenceRow(cohort, raw, { raw, visible: false }));
  }
  return { topics, evidence };
}

/** The inverse: current rows to the ontology document body (topics, evidence, redirects, replay seed). */
export function rowsToOntology(topicRows, evidenceRows) {
  const topics = [];
  const redirects = {};
  const replayTopics = [];
  for (const row of topicRows) {
    if (row.merged_into) redirects[row.topic_key] = row.merged_into;
    if (row.visible) topics.push(rowToTopic(row));
    if (row.raw_json) replayTopics.push(JSON.parse(row.raw_json));
  }
  const evidence = [];
  const replayEvidence = [];
  for (const row of evidenceRows) {
    if (row.visible) evidence.push(rowToEvidence(row));
    if (row.raw_json) replayEvidence.push(JSON.parse(row.raw_json));
  }
  topics.sort((a, b) => a.name.localeCompare(b.name) || a.id.localeCompare(b.id));
  evidence.sort((a, b) => a.topic_id.localeCompare(b.topic_id) || b.score - a.score || a.record_id.localeCompare(b.record_id));
  replayTopics.sort((a, b) => a.id.localeCompare(b.id));
  replayEvidence.sort((a, b) => replayEvidenceKey(a).localeCompare(replayEvidenceKey(b)));
  return { topics, evidence, topic_redirects: redirects, correction_replay: { schema_version: 1, topics: replayTopics, evidence: replayEvidence } };
}

export function coverageRows(cohort, coverage) {
  const { unsupported_inputs: unsupported = [], ...summary } = coverage ?? {};
  const rows = new Map();
  const put = (section, seq, payload) => {
    const row = withHash({ cohort_id: cohort.cohortId, epoch: cohort.epoch, section, seq, payload_json: json(payload, 24576, `coverage ${section}`) });
    rows.set(`${section}.${seq}`, row);
  };
  put('summary', 0, summary);
  // Chunked by serialized size so one long list never reaches a row bound.
  let chunk = [];
  let seq = 0;
  for (const item of unsupported) {
    if (chunk.length && JSON.stringify([...chunk, item]).length > 16000) { put('unsupported', seq++, chunk); chunk = []; }
    chunk.push(item);
  }
  if (chunk.length) put('unsupported', seq, chunk);
  return rows;
}

export function rowsToCoverage(rows) {
  const summary = rows.find((r) => r.section === 'summary');
  const unsupported = rows.filter((r) => r.section === 'unsupported').sort((a, b) => a.seq - b.seq).flatMap((r) => JSON.parse(r.payload_json));
  return { ...(summary ? JSON.parse(summary.payload_json) : {}), unsupported_inputs: unsupported };
}

export function jobStatusRow(cohort, status, { storagePhase = 'files', importSummary = null, previous = null } = {}) {
  const row = {
    cohort_id: cohort.cohortId,
    epoch: cohort.epoch,
    bound_agent_npub: status.bound_agent_npub,
    schedule_state: status.schedule_state,
    assignment_revision_seen: status.assignment_revision_seen ?? 0,
    autopilot_job_id: status.autopilot_job_id ?? null,
    pipeline_definition_id: status.pipeline_definition_id ?? null,
    cron_expression: status.cron_expression ?? null,
    timezone: status.timezone ?? null,
    last_run_at: isoOrNull(status.last_run_at),
    last_success_at: isoOrNull(status.last_success_at),
    last_error: status.last_error === null || status.last_error === undefined ? null : clampText(status.last_error, 2048, 'last error'),
    topic_count: status.topic_count ?? 0,
    evidence_count: status.evidence_count ?? 0,
    cursor_summary: status.cursor_summary === null || status.cursor_summary === undefined ? null : clampText(status.cursor_summary, 512, 'cursor summary'),
    snapshot_revision: String(status.snapshot_revision ?? 0),
    storage_phase: storagePhase,
    import_summary_json: json(importSummary ?? (previous?.import_summary_json ? JSON.parse(previous.import_summary_json) : {}), 4096, 'import summary'),
    body_json: json({ updated_at: status.updated_at, assignment_epoch: status.assignment_epoch ?? cohort.epoch, ...(status.storage ? { storage: status.storage } : {}) }, 8192, 'status detail'),
  };
  return row;
}

export function rowToJobStatus({ workspaceId, ownerNpub, appNpub }, row, coverage) {
  const body = JSON.parse(row.body_json || '{}');
  return {
    schema: M.SCHEMA_JOB_STATUS,
    schema_version: 1,
    workspace_id: workspaceId,
    workspace_owner_npub: ownerNpub,
    app_npub: appNpub,
    cohort_id: row.cohort_id,
    assignment_epoch: row.epoch,
    bound_agent_npub: row.bound_agent_npub,
    assignment_revision_seen: row.assignment_revision_seen,
    schedule_state: row.schedule_state,
    autopilot_job_id: row.autopilot_job_id ?? null,
    pipeline_definition_id: row.pipeline_definition_id ?? null,
    cron_expression: row.cron_expression ?? null,
    timezone: row.timezone ?? null,
    last_run_at: row.last_run_at ?? null,
    last_success_at: row.last_success_at ?? null,
    last_error: row.last_error ?? null,
    topic_count: row.topic_count,
    evidence_count: row.evidence_count,
    cursor_summary: row.cursor_summary ?? null,
    coverage,
    updated_at: body.updated_at ?? row.updated_at,
    ...(body.storage ? { storage: body.storage } : {}),
  };
}

/** Data columns of a table: what a row write may carry (system and server-owned fields never). */
let columnCache;
function dataColumns(table) {
  columnCache ??= Object.fromEntries(Object.entries(loadProfile().manifest.tables).map(([name, t]) => [name, {
    all: Object.entries(t.columns).filter(([c, d]) => c !== 'id' && !d.server).map(([c]) => c),
    mutable: Object.entries(t.columns).filter(([c, d]) => c !== 'id' && !d.server && !d.immutable).map(([c]) => c),
  }]));
  return columnCache[table];
}
export const stripSystem = (table, row) => Object.fromEntries(dataColumns(table).all.filter((c) => c in row).map((c) => [c, row[c]]));
/** An update carries only mutable columns: immutable ones (cohort, epoch, keys) never change and are not resent. */
export const forUpdate = (table, data) => Object.fromEntries(dataColumns(table).mutable.filter((c) => c in data).map((c) => [c, data[c]]));

/**
 * Operations that move `current` rows (row id -> server row) to the `next` data rows (logical id -> data). Unchanged rows (same
 * content hash) produce nothing; rows missing from `next` are pruned to a content-free row, never deleted; a new row inserts
 * at version 0 into the cohort channel.
 */
export function planWrites(table, cohort, current, next, prune) {
  const ops = [];
  for (const [logical, data] of next) {
    const key = rowId(cohort.cohortId, logical);
    const existing = current.get(key);
    if (!existing) ops.push({ table, key, kind: 'insert', expected_row_version: '0', data, container_id: cohort.channelId });
    else if (existing.content_sha256 !== data.content_sha256) ops.push({ table, key, kind: 'update', expected_row_version: String(existing.row_version), data: forUpdate(table, data) });
  }
  if (prune) {
    const wanted = new Set([...next.keys()].map((logical) => rowId(cohort.cohortId, logical)));
    for (const [key, existing] of current) {
      if (wanted.has(key)) continue;
      const pruned = prune(stripSystem(table, existing));
      if (pruned.content_sha256 !== existing.content_sha256) ops.push({ table, key, kind: 'update', expected_row_version: String(existing.row_version), data: forUpdate(table, pruned) });
    }
  }
  return ops;
}

export const pruneTopic = prunedTopic;
export const pruneCoverage = (row) => withHash({ ...row, payload_json: '[]' });
export const pruneEvidence = prunedEvidence;

/**
 * App Data v5 for one cohort. `request(method, path, body, headers)` is signed by the broker (never raw keys); the profile
 * header pins every call to the exact reviewed manifest version.
 */
export class CosTables {
  constructor({ request, workspaceId, appNpub, profile, profiles = [profile], cohort }) {
    this.request = request;
    this.profile = profile;
    // Every reviewed profile this checkout accepts; capabilityStatus adopts the one the workspace actually has installed.
    this.profiles = profiles;
    this.cohort = cohort;
    this.base = `/api/v5/workspaces/${encodeURIComponent(workspaceId.toLowerCase())}/apps/${encodeURIComponent(appNpub)}`;
    this.headers = { [PROFILE_HEADER]: String(profile.version) };
  }

  /** Adopts another bundled profile (version 4 while the keyword update is unapproved, then 5): requests carry that version's header. */
  adopt(profile) {
    this.profile = profile;
    this.headers = { [PROFILE_HEADER]: String(profile.version) };
  }

  /** A row's data limited to the columns the installed manifest defines, so a version 4 install never receives version 5 columns. */
  fitToProfile(table, data) {
    const columns = this.profile.manifest.tables[table]?.columns;
    return columns ? Object.fromEntries(Object.entries(data).filter(([c]) => c in columns)) : data;
  }

  call(method, path, body) {
    return this.request(method, `${this.base}/${path}`, body, this.headers);
  }

  /** The installation must be exactly the reviewed profile and every table active and verified; anything else is not ready. */
  async capabilityStatus() {
    const failure = (e) => {
      if (e.status === 404 && (e.code === 'not_installed' || e.body?.code === 'not_installed')) return { ready: false, reason: 'not_installed' };
      const code = e.code || e.body?.code;
      // Unreachable, rate limited or a 5xx is transient: the answer is unknown. `app_data_not_configured` is the instance saying it has no App Data at all.
      return { ready: false, reason: code || `http_${e.status ?? 'error'}`, transient: !e.status || e.status === 429 || (e.status >= 500 && code !== 'app_data_not_configured') };
    };
    let body;
    try {
      // The installed manifest is read without a read profile (a version the workspace has not installed would be refused outright);
      // the matching bundled profile is then adopted and the tables are checked through its own read profile.
      const installation = await this.request('GET', `${this.base}/capabilities`, undefined, {});
      if (installation?.contract !== 'app-data-v5') return { ready: false, reason: 'unsupported_contract' };
      const installed = this.profiles.find((p) => String(installation.storage_manifest_version) === String(p.version) && installation.storage_manifest_sha256 === p.sha256);
      if (!installed) return { ready: false, reason: 'manifest_not_approved', installed: { version: installation.storage_manifest_version ?? null, sha256: installation.storage_manifest_sha256 ?? null } };
      this.adopt(installed);
      body = await this.request('GET', `${this.base}/capabilities`, undefined, this.headers);
    } catch (e) {
      return failure(e);
    }
    if (body?.contract !== 'app-data-v5') return { ready: false, reason: 'unsupported_contract' };
    if (String(body.storage_manifest_version) !== String(this.profile.version) || body.storage_manifest_sha256 !== this.profile.sha256) {
      return { ready: false, reason: 'manifest_not_approved', installed: { version: body.storage_manifest_version ?? null, sha256: body.storage_manifest_sha256 ?? null } };
    }
    const byName = new Map((body.tables ?? []).map((t) => [t.name, t]));
    const ok = body.ready === true && TABLES.every((n) => byName.get(n)?.binding?.state === 'active' && byName.get(n)?.binding?.verified === true);
    return ok ? { ready: true } : { ready: false, reason: 'tables_unverified' };
  }

  /** Every visible row of a table for this cohort, by keyset pages of 200 ordered by changed_at (id breaks ties). */
  async queryAll(table, { since = null, order = 'changed_at', extraWhere = [] } = {}) {
    const rows = [];
    let after;
    const seen = new Set();
    for (let page = 0; page < 5000; page++) {
      const where = [{ column: 'container_id', op: 'eq', value: this.cohort.channelId }, ...extraWhere, ...(since ? [{ column: 'changed_at', op: 'gt', value: since }] : [])];
      const body = { where, order: [{ column: order, direction: 'asc' }], limit: PAGE, ...(after ? { after } : {}) };
      const res = await this.call('POST', `tables/${table}/query`, body);
      if (!Array.isArray(res?.rows)) throw new TableError('incomplete_query', `Incomplete ${table} query.`);
      for (const row of res.rows) if (!row.deleted_at && row.container_id === this.cohort.channelId) rows.push(row);
      if (!res.has_more) return rows;
      if (!res.after || seen.has(res.after) || res.rows.length === 0) throw new TableError('bad_cursor', `Invalid ${table} pagination cursor.`);
      seen.add(res.after);
      after = res.after;
    }
    throw new TableError('too_many_pages', `${table} has more pages than this run reads.`);
  }

  async readRow(table, key) {
    try {
      const res = await this.call('GET', `tables/${table}/rows/${encodeURIComponent(key)}`);
      return res?.row ?? null;
    } catch (e) {
      if (e.status === 404) return null;
      throw e;
    }
  }

  /** Atomic batches of at most 100 operations; a CAS conflict aborts the whole batch and surfaces as concurrent_change. */
  async applyOps(ops, { purpose }) {
    let applied = 0;
    for (let i = 0; i < ops.length; i += BATCH) {
      const chunk = ops.slice(i, i + BATCH);
      // Deterministic from the exact operations, so a retry after a lost answer replays Tower's receipt instead of double-writing.
      const mutation = `cos-${purpose}-${hash(chunk.map((o) => [o.table, o.key, o.kind, o.expected_row_version, o.data])).slice(0, 40)}`;
      try {
        const res = await this.call('POST', 'batch', { client_mutation_id: mutation, ops: chunk.map(({ table, key, kind, expected_row_version, data, container_id }) => ({ table, key, kind, expected_row_version, ...(data ? { data: this.fitToProfile(table, data) } : {}), ...(container_id ? { container_id } : {}) })) });
        if (res?.status !== 'committed') throw new TableError('write_uncertain', 'Batch outcome is not confirmed committed.');
        applied += chunk.length;
      } catch (e) {
        if (e instanceof TableError) throw e;
        if (e.status === 409) throw new TableError('concurrent_change', 'The topic index changed during this run; retry on the next run.', { conflict: e.body ?? null, applied });
        throw e;
      }
    }
    return applied;
  }

  /** Current rows of this cohort keyed by row id, plus a token that changes whenever any row version changes. */
  async snapshot(table, options) {
    const rows = await this.queryAll(table, options);
    const byKey = new Map(rows.map((r) => [r.id, r]));
    const token = M.sha256Hex(Buffer.from([...byKey.values()].map((r) => `${r.id}@${r.row_version}`).sort().join('\n')));
    return { rows, byKey, token };
  }
}

export function createAppDataRequest({ baseUrl, sign, fetchImpl = fetch }) {
  const origin = String(baseUrl || '').replace(/\/+$/, '');
  if (!/^https?:\/\//.test(origin)) throw new Error('--tower must be an http(s) origin');
  return async function request(method, pathname, body, headers = {}) {
    const url = `${origin}${pathname}`;
    const bytes = body === undefined ? null : Buffer.from(JSON.stringify(body));
    const { authorization } = await sign(url, method, bytes);
    const response = await fetchImpl(url, { method, headers: { Authorization: authorization, Accept: 'application/json', ...headers, ...(bytes ? { 'Content-Type': 'application/json' } : {}) }, body: bytes ?? undefined });
    const text = await response.text();
    let parsed = null;
    try { parsed = text ? JSON.parse(text) : null; } catch { /* not JSON */ }
    if (!response.ok) {
      const error = new Error(`${response.status} ${parsed?.code || parsed?.error?.code || ''}`.trim());
      error.status = response.status;
      error.code = parsed?.code || parsed?.error?.code;
      error.body = parsed;
      throw error;
    }
    return parsed;
  };
}
