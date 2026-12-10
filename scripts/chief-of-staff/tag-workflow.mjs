import * as M from './model.mjs';
import * as T from './tables.mjs';
import * as TS from './table-store.mjs';
import * as Tags from './tags.mjs';
import { assertActiveAssignment, publishJobStatus, publishOntologySnapshot, readCohortState } from './sync.mjs';

/**
 * Topic tagging runs: the one-off retag of every existing topic and the weekly accuracy review, both as batches the agent
 * judges (docs/chief-of-staff-tables.md, "Topic keywords").
 *
 *   prepare  returns the next batch after the run's cursor, with what the agent needs to judge each topic;
 *   apply    validates the agent's proposals against that exact batch, keeps owner corrections final, writes the changed rows and
 *            advances the cursor. A crash between the two repeats the batch; nothing is skipped.
 *
 * A run is identified by its id and kept in the local source index's metadata, so a stopped run resumes where it ended.
 */
/** `retag` tags every topic without keywords once, `review` rechecks all topics weekly, `new` tags the few untagged topics each hourly run. */
export const RUN_KINDS = ['retag', 'review', 'new'];
const MAX_CONFLICT_RETRIES = 3;

const runKey = (id) => `tag_run:${id}`;
const batchKey = (id) => `tag_batch:${id}`;
const fail = (code, message, extra = {}) => Object.assign(new T.TableError(code, message), extra);

function checkRunId(id) {
  if (!/^[A-Za-z0-9._-]{4,64}$/.test(String(id ?? ''))) throw fail('bad_run_id', 'A run id of 4 to 64 letters, digits, dots, dashes or underscores is required.');
  return id;
}

/** Tagging writes the version 5 columns, so it refuses to start before the owner has approved that manifest. */
function requireKeywordColumns(client) {
  const version = client.cosStorage?.profile?.version ?? 0;
  if (version < T.KEYWORD_PROFILE_VERSION) throw fail('keywords_not_installed', `Topic keywords need manifest version ${T.KEYWORD_PROFILE_VERSION}; this workspace has version ${version || 'unknown'}. The owner approves it on Manage Workspace > NStack Schema.`, { retryable: false });
}

function loadRun(store, runId, { kind, all, now, create }) {
  const existing = store.getMeta(runKey(runId));
  if (existing) {
    if (kind && existing.kind !== kind) throw fail('run_kind_mismatch', `Run ${runId} is a ${existing.kind} run.`);
    return existing;
  }
  if (!create) throw fail('unknown_run', `No tagging run ${runId} on this host.`);
  const run = { run_id: runId, kind, all: Boolean(all), started_at: now.toISOString(), cursor: null, done: false, totals: { reviewed: 0, updated: 0, unchanged: 0, rejected: 0, skipped: 0, owner_words_kept: 0 }, batches: 0 };
  store.setMeta(runKey(runId), run, now);
  return run;
}

const summaryOf = (run, total) => ({ run_id: run.run_id, kind: run.kind, started_at: run.started_at, topics_total: total, batches: run.batches, ...run.totals, done: run.done });

export async function prepareTagBatch(client, store, ctx, { runId, kind = 'retag', all = false, limit = Tags.DEFAULT_BATCH, now = new Date() }) {
  checkRunId(runId);
  if (!RUN_KINDS.includes(kind)) throw fail('bad_run_kind', `Run kind must be one of ${RUN_KINDS.join(', ')}.`);
  const state = await readCohortState(client, ctx);
  if (state.state !== 'ready') throw fail('cohort_not_ready', 'The Chief of Staff cohort is not set up.');
  // The hourly and weekly runs cost nothing and fail nothing before the owner approves version 5; the manager's retag says why it cannot start.
  if (kind !== 'retag' && (client.cosStorage?.profile?.version ?? 0) < T.KEYWORD_PROFILE_VERSION) return { ok: true, done: true, skipped: 'keywords_not_installed' };
  requireKeywordColumns(client);
  const run = loadRun(store, runId, { kind, all, now, create: true });
  const doc = state.ontology.document;
  const { batch, remaining, total } = Tags.nextBatch(doc.topics, { cursor: run.cursor, kind: run.kind, all: run.all, limit: Math.max(1, Math.min(Number(limit) || Tags.DEFAULT_BATCH, 40)) });
  if (!batch.length) {
    run.done = true;
    store.setMeta(runKey(runId), run, now);
    return { ok: true, done: true, assignment_epoch: ctx.assignmentEpoch, run: summaryOf(run, total) };
  }
  const byId = new Map(doc.topics.map((t) => [t.id, t]));
  const topics = batch.map((t) => Tags.describeTopic(t, doc.evidence, byId));
  const digest = M.sha256Hex(Buffer.from(M.canonicalJson(topics)));
  store.setMeta(batchKey(runId), { digest, ids: topics.map((t) => t.id) }, now);
  return { ok: true, done: false, assignment_epoch: ctx.assignmentEpoch, batch_digest: digest, run: summaryOf(run, total), remaining_after_batch: remaining, topics, instructions: Tags.TAG_INSTRUCTIONS };
}

export async function applyTagBatch(client, store, ctx, { runId, proposals, expectedDigest = null, now = new Date(), subscriptionId = null }) {
  checkRunId(runId);
  if (!M.isObject(proposals) || proposals.schema !== Tags.TAG_PROPOSALS_SCHEMA || !Array.isArray(proposals.topics)) throw fail('bad_proposals', `Proposals must be an object {schema:"${Tags.TAG_PROPOSALS_SCHEMA}", topics:[…]}.`);
  const prepared = store.getMeta(batchKey(runId));
  if (!prepared) throw fail('no_prepared_batch', 'Run tag-prepare before tag-apply.');
  if (expectedDigest && expectedDigest !== prepared.digest) throw fail('batch_digest_mismatch', `Prepared batch digest mismatch: expected ${expectedDigest}, stored ${prepared.digest}.`);
  const inBatch = new Set(prepared.ids);
  const byProposal = new Map();
  const rejected = [];
  for (const p of proposals.topics) {
    if (!M.isObject(p) || typeof p.id !== 'string') { rejected.push({ id: null, reason: 'malformed' }); continue; }
    if (!inBatch.has(p.id)) { rejected.push({ id: p.id, reason: 'not_in_batch' }); continue; }
    if (byProposal.has(p.id)) { rejected.push({ id: p.id, reason: 'duplicate' }); continue; }
    byProposal.set(p.id, p);
  }

  for (let attempt = 0; ; attempt++) {
    try {
      return await applyOnce();
    } catch (e) {
      if (e.code === 'concurrent_change' && attempt < MAX_CONFLICT_RETRIES) continue;
      throw e;
    }
  }

  async function applyOnce() {
    const state = await readCohortState(client, ctx);
    if (state.state !== 'ready') throw fail('cohort_not_ready', 'The Chief of Staff cohort is not set up.');
    requireKeywordColumns(client);
    const run = loadRun(store, runId, { create: false });
    const doc = state.ontology.document;
    const seed = M.correctionReplaySeed(doc, { strict: true });
    const appliedById = new Map(doc.topics.map((t) => [t.id, t]));
    const outcomes = [];
    const rawTopics = seed.topics.map((raw) => {
      const p = byProposal.get(raw.id);
      const current = appliedById.get(raw.id);
      if (!p || !current) return raw;
      const result = Tags.proposeTags(raw, current, { keywords: p.keywords, aliases: p.aliases_add });
      if (!result.ok) {
        outcomes.push({ id: raw.id, outcome: 'rejected', reason: result.reason });
        // A first tagging that failed is recorded as tried, so the hourly run does not repeat it; the weekly review looks again.
        return run.kind !== 'review' && !raw.keywords_tagged_at ? { ...raw, keywords_tagged_at: now.toISOString() } : raw;
      }
      const same = JSON.stringify(Tags.keywordEntries(raw).map((k) => k.keyword)) === JSON.stringify(result.keywords.map((k) => k.keyword)) && JSON.stringify(raw.aliases ?? []) === JSON.stringify(result.aliases);
      const owner = Tags.keywordEntries(current).filter((k) => k.provenance === Tags.OWNER).length;
      outcomes.push({ id: raw.id, outcome: same ? 'unchanged' : 'updated', owner_words_kept: owner, dropped: result.dropped.length ? result.dropped : undefined });
      if (same && raw.keywords_tagged_at) return raw;
      return { ...raw, keywords: result.keywords, aliases: result.aliases, keywords_tagged_at: raw.keywords_tagged_at ?? now.toISOString(), ...(same ? {} : { keywords_updated_at: now.toISOString() }) };
    });
    const facts = { ownerNpub: ctx.ownerNpub, agentNpub: ctx.agentNpub };
    const rawEvidence = Tags.enrichEvidence(seed.evidence, store, facts);
    const rawWithActivity = Tags.withLastHumanActivity(rawTopics, rawEvidence);
    const applied = M.applyCorrections(rawWithActivity, rawEvidence, state.corrections.document.corrections);
    applied.topics = Tags.withLastHumanActivity(applied.topics, applied.evidence);

    const postCheck = await assertActiveAssignment(client, { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub, agentNpub: ctx.agentNpub, adapter: M.PLAINTEXT_ADAPTER, subscriptionId });
    if (!postCheck.ok || postCheck.assignment.assignment_revision !== ctx.assignmentEpoch) return { ok: false, aborted: 'stale_assignment', reason: postCheck.ok ? 'assignment_revision_changed_during_run' : postCheck.reason };

    // Progress is recorded with the batch, so the run summary and the cursor never disagree about what was written.
    const updated = outcomes.filter((o) => o.outcome === 'updated').length;
    const unchanged = outcomes.filter((o) => o.outcome === 'unchanged').length;
    const refused = outcomes.filter((o) => o.outcome === 'rejected');
    const nextRun = {
      ...run,
      cursor: [...prepared.ids].sort().at(-1),
      batches: run.batches + 1,
      totals: {
        reviewed: run.totals.reviewed + prepared.ids.length,
        updated: run.totals.updated + updated,
        unchanged: run.totals.unchanged + unchanged,
        rejected: run.totals.rejected + refused.length + rejected.length,
        skipped: run.totals.skipped + prepared.ids.filter((id) => !byProposal.has(id)).length,
        owner_words_kept: run.totals.owner_words_kept + outcomes.reduce((n, o) => n + (o.owner_words_kept ?? 0), 0),
      },
    };
    nextRun.done = Tags.nextBatch(applied.topics, { cursor: nextRun.cursor, kind: run.kind, all: run.all, limit: 1 }).batch.length === 0;

    const snapshot = M.validateOntology({
      schema: M.SCHEMA_ONTOLOGY, schema_version: 1, workspace_id: ctx.workspaceId, workspace_owner_npub: ctx.ownerNpub, app_npub: ctx.appNpub,
      cohort_id: M.cohortId(ctx.ownerNpub, ctx.agentNpub, ctx.assignmentEpoch), assignment_epoch: ctx.assignmentEpoch, cohort_kind: 'owner_agent_private',
      agent_npub: ctx.agentNpub, organisation_rules_version: 3, topic_redirects: { ...(doc.topic_redirects || {}), ...Object.fromEntries(applied.mergeRedirects) },
      snapshot_revision: doc.snapshot_revision + 1, assignment_revision_seen: postCheck.assignment.assignment_revision, generated_at: now.toISOString(),
      cursor: doc.cursor ?? { channels: {}, last_event_id: null }, coverage: doc.coverage, topics: applied.topics, evidence: applied.evidence,
      correction_replay: M.buildCorrectionReplay(rawWithActivity, rawEvidence, applied.topics, applied.evidence),
    }, { workspaceId: ctx.workspaceId, ownerNpub: ctx.ownerNpub, appNpub: ctx.appNpub });
    // A correction appended while this batch was judged must abort the write, never be lost.
    const publicationCorrections = await TS.readCorrections(state.tables, ctx);
    if (publicationCorrections.versionId !== state.corrections.versionId) throw fail('concurrent_change', 'A correction arrived before publication.');
    await publishOntologySnapshot(client, state, snapshot);
    await publishJobStatus(client, {
      ...ctx, now, snapshotRevision: snapshot.snapshot_revision, knownState: state,
      statusPatch: { coverage: { ...(state.jobStatus.document.coverage ?? doc.coverage), tag_review: { ...summaryOf(nextRun, doc.topics.length), updated_at: now.toISOString() } } },
    });
    store.setMeta(runKey(runId), nextRun, now);
    return {
      ok: true, done: nextRun.done, run: summaryOf(nextRun, doc.topics.length), snapshotRevision: snapshot.snapshot_revision,
      updated, unchanged, rejected: [...rejected, ...refused.map((o) => ({ id: o.id, reason: o.reason }))],
      skipped: prepared.ids.filter((id) => !byProposal.has(id)),
    };
  }
}

export function tagRunStatus(store, runId) {
  checkRunId(runId);
  const run = store.getMeta(runKey(runId));
  if (!run) throw fail('unknown_run', `No tagging run ${runId} on this host.`);
  return summaryOf(run, null);
}

/** ISO week of a moment in Perth (UTC+8, no daylight saving), so the weekly review of one week resumes instead of starting over. */
export function perthIsoWeek(now = new Date()) {
  const d = new Date(now.getTime() + 8 * 3600 * 1000);
  d.setUTCDate(d.getUTCDate() + 4 - (d.getUTCDay() || 7)); // the Thursday of this ISO week decides its year and number
  const week = Math.ceil(((d - Date.UTC(d.getUTCFullYear(), 0, 1)) / 86400000 + 1) / 7);
  return `${d.getUTCFullYear()}-W${String(week).padStart(2, '0')}`;
}

/** `weekly` is the scheduled review's id and names the current Perth week; every other id is used as given. */
export function resolveRunId(id, kind, now = new Date()) {
  if (id === 'weekly') return `review-${perthIsoWeek(now)}`;
  if (kind === 'new' && (!id || id === 'hourly')) return `new-${now.toISOString().slice(0, 13).replace(/\D/g, '')}`;
  return id;
}
