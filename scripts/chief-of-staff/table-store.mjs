import * as M from './model.mjs';
import * as T from './tables.mjs';

/**
 * Table-backed Chief of Staff state: reads a cohort's rows back into the same documents the File path uses, and writes only the
 * rows that changed. This is the only runtime storage for the topic index; it needs the owner-approved manifest (resolveStorageMode).
 */

export function cohortOf({ ownerNpub, agentNpub, assignmentEpoch, channelId }) {
  return { cohortId: M.cohortId(ownerNpub, agentNpub, assignmentEpoch), epoch: assignmentEpoch, channelId };
}

/** The tables client for one cohort, or null while the cohort still uses Files. */
export function tablesFor(client, ctx) {
  const cfg = client?.cosStorage;
  if (!cfg || cfg.mode !== 'tables') return null;
  return new T.CosTables({ request: cfg.request, workspaceId: ctx.workspaceId, appNpub: ctx.appNpub, profile: cfg.profile, cohort: cohortOf(ctx) });
}

const statusRowKey = (cohort) => T.rowId(cohort.cohortId, 'current');

export async function readJobStatusRow(tables) {
  const row = await tables.readRow('cos_job_status', statusRowKey(tables.cohort));
  return row && !row.deleted_at && row.container_id === tables.cohort.channelId ? row : null;
}

function correctionsFrom(snapshot, cohort, ctx) {
  const document = M.validateCorrections(
    {
      schema: M.SCHEMA_CORRECTIONS,
      schema_version: 1,
      workspace_id: ctx.workspaceId,
      workspace_owner_npub: ctx.ownerNpub,
      app_npub: ctx.appNpub,
      cohort_id: cohort.cohortId,
      assignment_epoch: cohort.epoch,
      corrections: snapshot.rows.map(T.rowToCorrection),
      updated_at: snapshot.rows.reduce((latest, r) => (r.authored_at > latest ? r.authored_at : latest), new Date(0).toISOString()),
    },
    { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub },
  );
  return { versionId: `rows:${snapshot.token.slice(0, 32)}`, document };
}

/** Only the corrections table (small, append-only): the cheap re-check right before a publication. */
export async function readCorrections(tables, ctx) {
  return correctionsFrom(await tables.snapshot('cos_corrections', { order: 'authored_at' }), tables.cohort, ctx);
}

/** Documents and CAS tokens for a ready table-backed cohort (the same shape readCohortState returns for Files). */
export async function readTableCohortState(tables, ctx) {
  const { cohort } = tables;
  const expected = { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub };
  const [topics, evidence, corrections, coverage, statusRow] = [
    await tables.snapshot('cos_topics'),
    await tables.snapshot('cos_evidence'),
    await tables.snapshot('cos_corrections', { order: 'authored_at' }),
    await tables.snapshot('cos_coverage', { order: 'section' }),
    await readJobStatusRow(tables),
  ];
  const now = new Date(0);
  const coverageDoc = T.rowsToCoverage(coverage.rows);
  const emptyStatus = M.emptyJobStatus({ ...ctx, now });
  const jobStatusDoc = M.validateJobStatus(
    statusRow
      ? T.rowToJobStatus(expected, statusRow, Object.keys(coverageDoc).length > 1 || coverageDoc.unsupported_inputs.length ? coverageDoc : emptyStatus.coverage)
      : { ...emptyStatus, cohort_id: cohort.cohortId, assignment_epoch: cohort.epoch },
    expected,
  );
  const body = T.rowsToOntology(topics.rows, evidence.rows);
  const ontologyDoc = M.validateOntology(
    {
      schema: M.SCHEMA_ONTOLOGY,
      schema_version: 1,
      workspace_id: ctx.workspaceId,
      workspace_owner_npub: ctx.ownerNpub,
      app_npub: ctx.appNpub,
      cohort_id: cohort.cohortId,
      assignment_epoch: cohort.epoch,
      cohort_kind: 'owner_agent_private',
      agent_npub: ctx.agentNpub,
      organisation_rules_version: 3,
      snapshot_revision: statusRow ? Number(statusRow.snapshot_revision) : 0,
      assignment_revision_seen: jobStatusDoc.assignment_revision_seen,
      generated_at: jobStatusDoc.last_success_at ?? jobStatusDoc.updated_at,
      cursor: { channels: {}, last_event_id: null },
      coverage: coverageDoc.supported_types ? coverageDoc : emptyStatus.coverage,
      ...body,
    },
    expected,
  );
  const correctionsRead = correctionsFrom(corrections, tables.cohort, ctx);
  return {
    state: 'ready',
    jobStatus: { versionId: statusRow ? `row:${statusRow.row_version}` : 'row:none', document: jobStatusDoc, row: statusRow },
    ontology: { versionId: `rows:${topics.token.slice(0, 32)}:${evidence.token.slice(0, 32)}`, document: ontologyDoc, rows: { topics: topics.byKey, evidence: evidence.byKey } },
    corrections: correctionsRead,
    coverageRows: coverage.byKey,
  };
}

/** Writes the changed topic/evidence rows of a new snapshot. Rows already holding the same content are not touched. */
export async function publishOntologyRows(tables, state, snapshot) {
  const { cohort } = tables;
  const next = T.ontologyToRows(cohort, snapshot);
  const ops = [
    ...T.planWrites('cos_topics', cohort, state.ontology.rows.topics, next.topics, T.pruneTopic),
    ...T.planWrites('cos_evidence', cohort, state.ontology.rows.evidence, next.evidence, T.pruneEvidence),
  ];
  const applied = await tables.applyOps(ops, { purpose: `ontology${snapshot.snapshot_revision}` });
  return { versionId: `rows:rev${snapshot.snapshot_revision}`, writtenRows: applied };
}

/**
 * Job status row plus coverage rows. `storage_phase` and the import summary are carried over from the current row, so a normal
 * pipeline run can never flip the cutover switch; only the explicit importer and cutover command change them.
 */
export async function publishJobStatusRows(tables, state, document, { storagePhase, importSummary, snapshotRevision } = {}) {
  const { cohort } = tables;
  const current = state.jobStatus.row;
  const data = T.jobStatusRow(cohort, { ...document, snapshot_revision: snapshotRevision ?? (current ? Number(current.snapshot_revision) : 0) }, { storagePhase: storagePhase ?? current?.storage_phase ?? 'active', importSummary, previous: current });
  const key = statusRowKey(cohort);
  const ops = [];
  if (!current) ops.push({ table: 'cos_job_status', key, kind: 'insert', expected_row_version: '0', data: { ...data }, container_id: cohort.channelId });
  else ops.push({ table: 'cos_job_status', key, kind: 'update', expected_row_version: String(current.row_version), data: T.forUpdate('cos_job_status', data) });
  if (document.coverage) ops.push(...T.planWrites('cos_coverage', cohort, state.coverageRows ?? new Map(), T.coverageRows(cohort, document.coverage), T.pruneCoverage));
  await tables.applyOps(ops, { purpose: 'status' });
  return { versionId: 'row', document };
}

/** Append one correction; replaying an id already present is a no-op. */
export async function appendCorrectionRow(tables, correction) {
  const { cohort } = tables;
  const key = T.rowId(cohort.cohortId, correction.id);
  const existing = await tables.readRow('cos_corrections', key);
  if (existing && !existing.deleted_at) return { changed: false };
  await tables.applyOps([{ table: 'cos_corrections', key, kind: 'insert', expected_row_version: '0', data: T.correctionRow(cohort, correction), container_id: cohort.channelId }], { purpose: 'correction' });
  return { changed: true };
}

/**
 * Whether the tables can serve this cohort. They can when the owner approved the exact reviewed manifest and every table is active
 * and verified (capability check), and the cohort is either new (no status row yet) or its status row says `storage_phase = active`
 * (the one-off migration finished: `import-tables`, then `cutover-tables`). A row still on `files`/`imported` means a legacy index
 * was only partly migrated, so the run stops instead of rebuilding over it. There is no Files alternative in any answer.
 */
export async function resolveStorageMode(tables) {
  const capability = await tables.capabilityStatus();
  if (!capability.ready) return { mode: 'unavailable', reason: capability.reason, capability };
  const row = await readJobStatusRow(tables);
  if (!row) return { mode: 'tables', reason: 'new_cohort', capability, row: null };
  if (row.storage_phase === 'active') return { mode: 'tables', reason: 'active', capability, row };
  return { mode: 'unavailable', reason: 'not_cut_over', capability, row };
}

/** A visible, actionable reason for an unavailable index (shown to operators; the app has its own wording). */
export function describeUnavailable(decision) {
  if (decision.reason === 'not_cut_over') return 'The topic index migration is not finished for this cohort (import-tables, then cutover-tables).';
  return `The Chief of Staff tables are not ready (${decision.reason}); the owner must approve the reviewed manifest in NStack Schema.`;
}
