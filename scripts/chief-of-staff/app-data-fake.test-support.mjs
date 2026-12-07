import crypto from 'node:crypto';
import * as M from './model.mjs';

/**
 * A small in-memory App Data v5 server for the Chief of Staff tables. It enforces what the real engine enforces for these tables,
 * taken from the reviewed manifest itself: column types, text bounds, enums, server-owned and immutable columns, container policy
 * (read/write on the row's channel), CAS, atomic batches and mutation-id receipts. It is a model for tests, not a substitute for
 * the Tower fixture suite.
 */
export function createFakeAppData({ workspaceId, appNpub, profile, canRead, canWrite, installed = true, ready = true, storage = null }) {
  const state = { rows: new Map(), receipts: new Map(), clock: 0, calls: [], installed, ready, failWith: null, storage: storage ?? { version: profile.version, sha256: profile.sha256 }, tableActive: true };
  const base = `/api/v5/workspaces/${workspaceId.toLowerCase()}/apps/${appNpub}`;
  const http = (status, body = {}) => Object.assign(new Error(`${status} ${body.code ?? ''}`), { status, code: body.code, body });
  const tableDef = (t) => profile.manifest.tables[t];
  const keyOf = (t, id) => `${t}/${id}`;
  const tick = () => new Date(Date.UTC(2026, 11, 7, 0, 0, 0) + ++state.clock * 1000).toISOString();

  function validate(table, data, kind) {
    const def = tableDef(table);
    for (const [name, value] of Object.entries(data ?? {})) {
      const col = def.columns[name];
      if (!col) throw http(400, { code: `unknown_column:${name}` });
      if (col.server) throw http(400, { code: `server_column:${name}` });
      if (kind === 'update' && col.immutable) throw http(409, { code: `immutable_column:${name}` });
      if (value === null) { if (!col.nullable) throw http(422, { code: `null_forbidden:${name}` }); continue; }
      const bad = (what) => http(422, { code: `bad_${what}:${name}` });
      if (col.type === 'text' && (typeof value !== 'string' || value.length > col.max_len || (col.enum && !col.enum.includes(value)))) throw bad('text');
      if (col.type === 'int' && !Number.isInteger(value)) throw bad('int');
      if (col.type === 'bigint' && !(typeof value === 'string' && /^-?\d+$/.test(value))) throw bad('bigint');
      if (col.type === 'bool' && typeof value !== 'boolean') throw bad('bool');
      if (col.type === 'timestamptz' && !(typeof value === 'string' && Number.isFinite(Date.parse(value)))) throw bad('timestamp');
    }
    if (kind === 'insert') {
      for (const [name, col] of Object.entries(def.columns)) {
        if (name === 'id' || col.server || col.nullable || 'default' in col) continue;
        if (!(name in data)) throw http(422, { code: `missing_column:${name}` });
      }
    }
  }

  // Postgres hands timestamps back normalised (offset form, no needless fraction), not as the text that was written.
  const normalise = (table, data) => Object.fromEntries(Object.entries(data ?? {}).map(([k, v]) => [k, tableDef(table).columns[k]?.type === 'timestamptz' && typeof v === 'string' ? new Date(v).toISOString().replace(/\.000Z$/, '+00:00').replace('Z', '+00:00') : v]));

  function applyOp(rows, npub, op) {
    const def = tableDef(op.table);
    if (!def) throw http(404, { code: 'unavailable' });
    const key = keyOf(op.table, op.key);
    const current = rows.get(key);
    const need = (container, verb) => { if (!canWrite(npub, container, verb)) throw http(404, { code: 'unavailable' }); };
    if (op.kind === 'insert') {
      if (!op.container_id) throw http(422, { code: 'container_required' });
      need(op.container_id, 'insert');
      if (current) throw Object.assign(http(409, { code: 'conflict', conflict: true, table: op.table, key: op.key, row_version: current.row_version }), {});
      if (String(op.expected_row_version) !== '0') throw http(409, { code: 'conflict', conflict: true, table: op.table, key: op.key, row_version: '0' });
      validate(op.table, op.data, 'insert');
      for (const u of def.unique ?? []) {
        const mine = u.map((c) => (c === 'container_id' ? op.container_id : op.data[c]));
        for (const other of rows.values()) if (other.__table === op.table && !other.deleted_at && u.every((c, i) => other[c] === mine[i])) throw http(422, { code: 'constraint_violation' });
      }
      const defaults = Object.fromEntries(Object.entries(def.columns).filter(([, c]) => 'default' in c).map(([n, c]) => [n, c.default]));
      const row = { ...defaults, ...normalise(op.table, op.data), id: op.key, __table: op.table, container_id: op.container_id, row_version: '1', deleted_at: null, workspace_id: workspaceId };
      for (const [n, c] of Object.entries(def.columns)) if (c.server === 'now') row[n] = tick();
      rows.set(key, row);
      return row;
    }
    if (!current || current.deleted_at) throw http(404, { code: 'unavailable' });
    need(current.container_id, op.kind);
    if (def.profile === 'IH') throw http(405, { code: 'append_only' });
    if (String(current.row_version) !== String(op.expected_row_version)) throw http(409, { code: 'conflict', conflict: true, table: op.table, key: op.key, row_version: current.row_version, row: current });
    validate(op.table, op.data, 'update');
    const row = { ...current, ...normalise(op.table, op.data), row_version: String(BigInt(current.row_version) + 1n) };
    for (const [n, c] of Object.entries(def.columns)) if (c.server === 'now') row[n] = tick();
    if (op.kind === 'delete') row.deleted_at = tick();
    rows.set(key, row);
    return row;
  }

  const publicRow = ({ __table, ...row }) => row;

  async function handle(npub, method, path, body, headers = {}) {
    state.calls.push({ npub, method, path: path.slice(base.length + 1), body });
    if (state.failWith) throw state.failWith(method, path);
    if (!path.startsWith(`${base}/`)) throw http(404, { code: 'unavailable' });
    const sub = path.slice(base.length + 1);
    const wanted = headers['x-nstack-app-data-manifest-version'];
    if (sub === 'capabilities') {
      if (!state.installed) throw http(404, { code: 'not_installed' });
      const active = state.tableActive;
      return { contract: 'app-data-v5', storage_manifest_version: String(state.storage.version), storage_manifest_sha256: state.storage.sha256, manifest_version: wanted ? Number(wanted) : state.storage.version, ready: state.ready && active, tables: Object.keys(profile.manifest.tables).map((name) => ({ name, profile: tableDef(name).profile, binding: { state: active ? 'active' : 'missing', verified: active } })) };
    }
    if (wanted !== String(profile.version)) throw http(400, { code: 'missing_or_wrong_profile_header' });
    if (!state.installed || state.storage.version !== profile.version) throw http(404, { code: 'unavailable' });
    let m;
    if (sub === 'batch' && method === 'POST') {
      const hash = crypto.createHash('sha256').update(JSON.stringify(body.ops)).digest('hex');
      const receipt = state.receipts.get(body.client_mutation_id);
      if (receipt) { if (receipt.hash !== hash) throw http(409, { code: 'mutation_reuse' }); return { ...receipt.result, replayed: true }; }
      if (!Array.isArray(body.ops) || body.ops.length < 1 || body.ops.length > 100) throw http(400, { code: 'bad_batch_size' });
      const seen = new Set();
      const working = new Map(state.rows);
      const results = [];
      body.ops.forEach((op, index) => {
        const id = keyOf(op.table, op.key);
        if (seen.has(id)) throw http(400, { code: 'duplicate_batch_key' });
        seen.add(id);
        try { results.push({ row: publicRow(applyOp(working, npub, op)) }); } catch (e) { if (e.status === 409 && e.body?.conflict) e.body.failed_index = index; throw e; }
      });
      state.rows = working;
      const result = { status: 'committed', results };
      state.receipts.set(body.client_mutation_id, { hash, result });
      return result;
    }
    if ((m = sub.match(/^tables\/([a-z_]+)\/rows\/(.+)$/)) && method === 'GET') {
      const row = state.rows.get(keyOf(m[1], decodeURIComponent(m[2])));
      if (!row || !canRead(npub, row.container_id)) throw http(404, { code: 'unavailable' });
      return { row: publicRow(row) };
    }
    if ((m = sub.match(/^tables\/([a-z_]+)\/query$/)) && method === 'POST') {
      const table = m[1];
      const def = tableDef(table);
      const eq = Object.fromEntries((body.where ?? []).filter((w) => w.op === 'eq').map((w) => [w.column, w.value]));
      const order = body.order?.[0]?.column ?? 'id';
      const cols = [...Object.keys(eq), order];
      const indexed = (order === 'id' && !Object.keys(eq).length) || (def.indexes ?? []).some((ix) => cols.every((c, n) => ix[n] === c));
      if (!indexed) throw http(400, { code: 'unindexed_query' });
      let rows = [...state.rows.values()].filter((r) => r.__table === table && canRead(npub, r.container_id));
      for (const w of body.where ?? []) {
        if (w.op === 'eq') rows = rows.filter((r) => r[w.column] === w.value);
        else if (w.op === 'gt') rows = rows.filter((r) => r[w.column] > w.value);
        else throw http(400, { code: 'bad_op' });
      }
      rows.sort((a, b) => (a[order] < b[order] ? -1 : a[order] > b[order] ? 1 : a.id < b.id ? -1 : 1));
      const start = body.after ? Number(Buffer.from(body.after, 'base64').toString()) : 0;
      const limit = Math.min(body.limit ?? 50, 200);
      const page = rows.slice(start, start + limit);
      const more = start + limit < rows.length;
      return { rows: page.map(publicRow), after: more ? Buffer.from(String(start + limit)).toString('base64') : null, has_more: more };
    }
    throw http(404, { code: 'unavailable' });
  }

  return { state, requestAs: (npub) => (method, path, body, headers) => handle(npub, method, path, body, headers), rowsOf: (table) => [...state.rows.values()].filter((r) => r.__table === table).map(publicRow) };
}
