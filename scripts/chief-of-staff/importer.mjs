import * as M from './model.mjs';
import * as T from './tables.mjs';
import * as TS from './table-store.mjs';
import * as Sync from './sync.mjs';

/**
 * ONE-OFF MIGRATION TOOL, not a runtime path. Imports a cohort's legacy index Files into its tables (idempotent) and performs the
 * deliberate cutover that marks the tables active. The Files are only ever read, except one marker written into the job-status File
 * so installed clients that still read it learn the index moved. The scheduled pipeline and every app screen read tables only and
 * never import this module. There is no rollback to Files: no runtime can read them any more.
 */

/** The legacy Files for a cohort (migration only). */
async function readFilesState(client, ctx, adapter) {
  const cohort = await Sync.discoverCohort(client, { ...ctx, withFiles: true });
  if (cohort.state !== 'ready') return { state: cohort.state, cohort };
  const expected = { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub };
  const read = (file, validator) => Sync.readVerifiedFile(client, ctx.workspaceId, file.id, cohort.channel.id, validator, expected, adapter);
  const [jobStatus, ontology, corrections] = await Promise.all([read(cohort.files.jobStatus, M.validateJobStatus), read(cohort.files.ontology, M.validateOntology), read(cohort.files.corrections, M.validateCorrections)]);
  return { state: 'ready', cohort, jobStatus, ontology, corrections };
}

const canonicalBody = (doc) => M.sha256Hex(Buffer.from(M.canonicalJson({
  topics: doc.topics,
  evidence: doc.evidence,
  topic_redirects: doc.topic_redirects ?? {},
  replay: { topics: doc.correction_replay?.topics ?? [], evidence: doc.correction_replay?.evidence ?? [] },
})));

const sortedBody = (doc) => {
  // Order carries no meaning; compare content only.
  const byId = (a, b) => String(a.id).localeCompare(String(b.id));
  return {
    topics: [...doc.topics].sort(byId),
    evidence: [...doc.evidence].sort(byId),
    topic_redirects: Object.fromEntries(Object.entries(doc.topic_redirects ?? {}).sort()),
    correction_replay: { topics: [...(doc.correction_replay?.topics ?? [])].sort(byId), evidence: [...(doc.correction_replay?.evidence ?? [])].sort(byId) },
  };
};

function missingOnly(table, cohort, current, next) {
  const ops = [];
  for (const [logical, data] of next) {
    const key = T.rowId(cohort.cohortId, logical);
    if (!current.has(key)) ops.push({ table, key, kind: 'insert', expected_row_version: '0', data, container_id: cohort.channelId });
  }
  return ops;
}

/**
 * Reads the cohort's Files (never the tables) and writes the rows that are missing. With `refresh` it also brings changed rows up to
 * the Files (allowed only until cutover, while the Files are authoritative). Re-running with no change writes nothing.
 */
export const importTables = (client, ctx, options) => importTablesFromFiles(client, ctx, options);

async function importTablesFromFiles(client, ctx, { request, profile: given = null, refresh = false, adapter = M.PLAINTEXT_ADAPTER, now = new Date() }) {
  const files = await readFilesState(client, ctx, adapter);
  if (files.state !== 'ready') throw new T.TableError('cohort_not_ready', `Chief of Staff cohort for epoch ${ctx.assignmentEpoch} has no Files to import.`);
  const cohort = TS.cohortOf({ ...ctx, channelId: files.cohort.channel.id });
  const profiles = given ? [given] : T.loadProfiles();
  const tables = new T.CosTables({ request, workspaceId: ctx.workspaceId, appNpub: ctx.appNpub, profile: given ?? profiles.at(-1), profiles, cohort });
  const capability = await tables.capabilityStatus();
  if (!capability.ready) throw new T.TableError('manifest_not_approved', `The Chief of Staff tables are not installed and verified (${capability.reason}); the owner must approve the reviewed manifest first.`, { capability });
  const state = await TS.readTableCohortState(tables, ctx);
  if (state.jobStatus.row?.storage_phase === 'active') throw new T.TableError('already_cut_over', 'The tables are authoritative; the Files are frozen and cannot be imported again.');

  const ontology = files.ontology.document;
  const next = T.ontologyToRows(cohort, ontology);
  const plan = (table, current, rows, prune) => (refresh ? T.planWrites(table, cohort, current, rows, prune) : missingOnly(table, cohort, current, rows));
  const nextCoverage = T.coverageRows(cohort, ontology.coverage);
  const ops = [
    ...plan('cos_topics', state.ontology.rows.topics, next.topics, T.pruneTopic),
    ...plan('cos_evidence', state.ontology.rows.evidence, next.evidence, T.pruneEvidence),
    ...plan('cos_coverage', state.coverageRows, nextCoverage, T.pruneCoverage),
  ];
  const existingCorrections = new Set(state.corrections.document.corrections.map((c) => c.id));
  for (const c of files.corrections.document.corrections) {
    if (!existingCorrections.has(c.id)) ops.push({ table: 'cos_corrections', key: T.rowId(cohort.cohortId, c.id), kind: 'insert', expected_row_version: '0', data: T.correctionRow(cohort, c), container_id: cohort.channelId });
  }
  const written = await tables.applyOps(ops, { purpose: 'import' });

  const summary = {
    imported_at: now.toISOString(),
    files: { ontology_version_id: files.ontology.versionId, corrections_version_id: files.corrections.versionId, job_status_version_id: files.jobStatus.versionId },
    counts: { topics: ontology.topics.length, evidence: ontology.evidence.length, corrections: files.corrections.document.corrections.length, redirects: Object.keys(ontology.topic_redirects ?? {}).length },
    snapshot_revision: ontology.snapshot_revision,
    content_sha256: canonicalBody(ontology),
  };
  const after = await TS.readTableCohortState(tables, ctx);
  const verified = verifyAgainstFiles(after, files);
  if (!verified.ok) throw new T.TableError('import_verification_failed', `Imported rows do not match the Files: ${verified.reason}`, { verified });
  const phase = after.jobStatus.row?.storage_phase ?? 'files';
  // The status row is insert-once: an existing one keeps its phase; only its import summary refreshes.
  await TS.publishJobStatusRows(tables, after, { ...files.jobStatus.document, snapshot_revision: ontology.snapshot_revision }, { storagePhase: phase === 'files' ? 'imported' : phase, importSummary: summary, snapshotRevision: ontology.snapshot_revision });
  return { ok: true, written_rows: written, already_current: written === 0, summary, tables_phase: phase === 'files' ? 'imported' : phase };
}

/** Rows read back must reproduce the Files' index exactly (topics, evidence, redirects, replay seed) and corrections. */
export function verifyAgainstFiles(tableState, files) {
  const a = sortedBody(tableState.ontology.document);
  const b = sortedBody(files.ontology.document);
  for (const key of Object.keys(b)) {
    if (M.canonicalJson(a[key]) !== M.canonicalJson(b[key])) return { ok: false, reason: `${key} differ` };
  }
  const have = new Set(tableState.corrections.document.corrections.map((c) => c.id));
  const missing = files.corrections.document.corrections.filter((c) => !have.has(c.id));
  if (missing.length) return { ok: false, reason: `${missing.length} corrections missing` };
  return { ok: true };
}

/**
 * The deliberate switch: tables become authoritative for this cohort and the Files freeze. Requires the owner to have accepted that
 * installed clients without table support keep showing the last Files snapshot. Refreshes and verifies first; refuses if the Files
 * moved since, or if the tables are not approved.
 */
export const cutoverTables = (client, ctx, options) => cutoverTablesFromFiles(client, ctx, options);

async function cutoverTablesFromFiles(client, ctx, { request, profile: given = null, acceptFrozenFiles = false, adapter = M.PLAINTEXT_ADAPTER, now = new Date() }) {
  if (acceptFrozenFiles !== true) throw new T.TableError('acceptance_required', 'Cutover freezes the Files: installed clients without table support will show the last Files snapshot. Pass --accept-frozen-files-snapshot only after the owner accepted that.');
  const imported = await importTablesFromFiles(client, ctx, { request, profile: given, refresh: true, adapter, now });
  const files = await readFilesState(client, ctx, adapter);
  if (files.ontology.versionId !== imported.summary.files.ontology_version_id || files.corrections.versionId !== imported.summary.files.corrections_version_id) {
    throw new T.TableError('files_changed_during_cutover', 'The Files changed while cutting over; run again while the scheduled job is idle.');
  }
  const cohort = TS.cohortOf({ ...ctx, channelId: files.cohort.channel.id });
  const profiles = given ? [given] : T.loadProfiles();
  const tables = new T.CosTables({ request, workspaceId: ctx.workspaceId, appNpub: ctx.appNpub, profile: given ?? profiles.at(-1), profiles, cohort });
  await tables.capabilityStatus(); // adopts the installed bundled profile (its read header) before any read
  const state = await TS.readTableCohortState(tables, ctx);
  const storage = { mode: 'tables', cutover_at: now.toISOString(), profile_version: tables.profile.version, profile_sha256: tables.profile.sha256 };
  await TS.publishJobStatusRows(tables, state, { ...state.jobStatus.document, storage, updated_at: now.toISOString() }, { storagePhase: 'active', importSummary: imported.summary });
  // Durable marker for hosts and clients that only read the Files: the index moved, this version is the last one.
  const marked = M.validateJobStatus({ ...files.jobStatus.document, storage, updated_at: now.toISOString() }, { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub });
  await Sync.writeVerifiedVersion(client, files.cohort.files.jobStatus.id, files.jobStatus.versionId, M.encodeEnvelope(marked, adapter), M.MIME_JOB_STATUS, M.FILE_NAME_JOB_STATUS);
  return { ok: true, cut_over: true, storage, summary: imported.summary };
}
