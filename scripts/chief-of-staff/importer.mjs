import * as M from './model.mjs';
import * as T from './tables.mjs';
import * as TS from './table-store.mjs';
import * as Sync from './sync.mjs';

/**
 * One-off, idempotent import of a cohort's Files into its tables, and the deliberate cutover that makes the tables authoritative.
 * The Files are only ever read here; they stay as the frozen backup. Nothing in this module runs from the scheduled pipeline.
 */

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
export const importTables = (client, ctx, options) => Sync.withFilesOnly(client, () => importTablesFromFiles(client, ctx, options));

async function importTablesFromFiles(client, ctx, { request, profile = T.loadProfile(), refresh = false, adapter = M.PLAINTEXT_ADAPTER, now = new Date() }) {
  const files = await Sync.readCohortState(client, { ...ctx, adapter });
  if (files.state !== 'ready') throw new T.TableError('cohort_not_ready', `Chief of Staff cohort for epoch ${ctx.assignmentEpoch} has no Files to import.`);
  const cohort = TS.cohortOf({ ...ctx, channelId: files.cohort.channel.id });
  const tables = new T.CosTables({ request, workspaceId: ctx.workspaceId, appNpub: ctx.appNpub, profile, cohort });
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
export const cutoverTables = (client, ctx, options) => Sync.withFilesOnly(client, () => cutoverTablesFromFiles(client, ctx, options));

async function cutoverTablesFromFiles(client, ctx, { request, profile = T.loadProfile(), acceptFrozenFiles = false, adapter = M.PLAINTEXT_ADAPTER, now = new Date() }) {
  if (acceptFrozenFiles !== true) throw new T.TableError('acceptance_required', 'Cutover freezes the Files: installed clients without table support will show the last Files snapshot. Pass --accept-frozen-files-snapshot only after the owner accepted that.');
  const imported = await importTablesFromFiles(client, ctx, { request, profile, refresh: true, adapter, now });
  const files = await Sync.readCohortState(client, { ...ctx, adapter });
  if (files.ontology.versionId !== imported.summary.files.ontology_version_id || files.corrections.versionId !== imported.summary.files.corrections_version_id) {
    throw new T.TableError('files_changed_during_cutover', 'The Files changed while cutting over; run again while the scheduled job is idle.');
  }
  const cohort = TS.cohortOf({ ...ctx, channelId: files.cohort.channel.id });
  const tables = new T.CosTables({ request, workspaceId: ctx.workspaceId, appNpub: ctx.appNpub, profile, cohort });
  const state = await TS.readTableCohortState(tables, ctx);
  const storage = { mode: 'tables', cutover_at: now.toISOString(), profile_version: profile.version, profile_sha256: profile.sha256 };
  await TS.publishJobStatusRows(tables, state, { ...state.jobStatus.document, storage, updated_at: now.toISOString() }, { storagePhase: 'active', importSummary: imported.summary });
  // Durable marker for hosts and clients that only read the Files: the index moved, this version is the last one.
  await Sync.publishJobStatus(client, { ...ctx, adapter, now, statusPatch: { storage } });
  return { ok: true, cut_over: true, storage, summary: imported.summary };
}

/**
 * The way back: the Files become authoritative again with everything the tables hold (topics, evidence, corrections, status), then
 * the cohort's phase returns to `imported`. Fails, changing nothing, when the index no longer fits a File (4 MiB). The Files are
 * written first and the phase last, so there is never a moment where neither storage is current.
 */
export const rollbackTables = (client, ctx, options) => Sync.withFilesOnly(client, () => rollbackTablesToFiles(client, ctx, options));

async function rollbackTablesToFiles(client, ctx, { request, profile = T.loadProfile(), adapter = M.PLAINTEXT_ADAPTER, now = new Date() }) {
  const files = await Sync.readCohortState(client, { ...ctx, adapter });
  if (files.state !== 'ready') throw new T.TableError('cohort_not_ready', 'The Files for this cohort are missing; nothing to restore into.');
  const cohort = TS.cohortOf({ ...ctx, channelId: files.cohort.channel.id });
  const tables = new T.CosTables({ request, workspaceId: ctx.workspaceId, appNpub: ctx.appNpub, profile, cohort });
  const capability = await tables.capabilityStatus();
  if (!capability.ready) throw new T.TableError('manifest_not_approved', `The tables cannot be read (${capability.reason}); nothing was changed.`, { capability });
  const state = await TS.readTableCohortState(tables, ctx);
  if (state.jobStatus.row?.storage_phase !== 'active') throw new T.TableError('not_cut_over', 'This cohort is not on tables; nothing to roll back.');

  const snapshot = M.validateOntology({ ...state.ontology.document, snapshot_revision: Math.max(state.ontology.document.snapshot_revision, files.ontology.document.snapshot_revision) }, { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub });
  const ontologyBytes = M.encodeEnvelope(snapshot, adapter);
  const have = new Set(files.corrections.document.corrections.map((c) => c.id));
  const added = state.corrections.document.corrections.filter((c) => !have.has(c.id));
  const corrections = M.validateCorrections({ ...files.corrections.document, corrections: [...files.corrections.document.corrections, ...added], updated_at: now.toISOString() }, { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub });
  const correctionBytes = M.encodeEnvelope(corrections, adapter);
  if (ontologyBytes.length > M.MAX_BYTES || correctionBytes.length > M.MAX_BYTES) {
    throw new T.TableError('too_large_for_files', 'The index no longer fits a File (4 MiB); it stays on tables. Nothing was changed.');
  }
  await Sync.writeVerifiedVersion(client, files.cohort.files.ontology.id, files.ontology.versionId, ontologyBytes, M.MIME_ONTOLOGY, M.FILE_NAME_ONTOLOGY);
  if (added.length) await Sync.writeVerifiedVersion(client, files.cohort.files.corrections.id, files.corrections.versionId, correctionBytes, M.MIME_CORRECTIONS, M.FILE_NAME_CORRECTIONS);
  const status = state.jobStatus.document;
  await Sync.publishJobStatus(client, {
    ...ctx, adapter, now,
    statusPatch: { ...Object.fromEntries(['schedule_state', 'autopilot_job_id', 'pipeline_definition_id', 'cron_expression', 'timezone', 'last_run_at', 'last_success_at', 'last_error', 'topic_count', 'evidence_count', 'cursor_summary', 'coverage'].map((k) => [k, status[k]])), assignment_revision_seen: status.assignment_revision_seen, storage: { mode: 'files', rolled_back_at: now.toISOString() } },
  });
  await TS.publishJobStatusRows(tables, state, { ...status, updated_at: now.toISOString(), storage: { mode: 'files', rolled_back_at: now.toISOString() } }, { storagePhase: 'imported' });
  return { ok: true, rolled_back: true, restored: { topics: snapshot.topics.length, evidence: snapshot.evidence.length, corrections_added: added.length } };
}
