#!/usr/bin/env node
// Typed-workspace Personal Inbox profile. The Inbox tables are the shipped core inbox tables restated in the grammar the typed
// App Data engine enforces: container policy on the Inbox channel through registered channel permissions. What the typed grammar
// cannot express is dropped and replaced by an exact-grant rule (docs/typed-personal-inbox.md). Each profile is one additive
// manifest over one frozen installed base; NStack never reuses a version.
import { createHash } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';
const root = fileURLToPath(new URL('../', import.meta.url));
const canonical = value => Array.isArray(value) ? value.map(canonical) : value && typeof value === 'object' ? Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])])) : value;
const digest = value => createHash('sha256').update(JSON.stringify(canonical(value))).digest('hex');
const core = JSON.parse(await readFile(resolve(root, 'core/src/main/resources/app-schema/ambulando-core-v1.json'), 'utf8')).manifest;
// Frozen installed typed manifests this build may extend: file name -> expected checksum.
const bases = [['typed-ambulando-app-data-v2-a1372dc9.json', 'a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf']];
const inboxTables = ['inbox_bindings', 'capture_items', 'capture_preparations', 'capture_proposals', 'proposal_options', 'capture_selections', 'capture_handoffs'];
const verbs = { 'ambulando.inbox_read': 'channel.read', 'ambulando.inbox_human': 'channel.write', 'ambulando.inbox_producer': 'comment.create' };
const verbOf = { 'ambulando.read': 'ambulando.inbox_read', 'ambulando.manage': 'ambulando.inbox_human', 'ambulando.write': 'ambulando.inbox_producer' };
const profiles = [];
for (const [file, expected] of bases) {
  const base = JSON.parse(await readFile(resolve(root, 'tools/app-schema-baselines', file), 'utf8'));
  if (digest(base) !== expected) throw new Error(`baseline ${file} does not match its recorded checksum`);
  const manifest = JSON.parse(JSON.stringify(base));
  manifest.version = base.version + 1;
  manifest.verbs = { ...(base.verbs ?? {}), ...verbs };
  for (const name of inboxTables) {
    const table = JSON.parse(JSON.stringify(core.tables[name]));
    delete table.revision_history;
    const foreign = (table.foreign_keys ?? []).filter(fk => !['messages', 'threads'].includes(fk.table)).map(({ same_creator, ...fk }) => fk);
    if (foreign.length) table.foreign_keys = foreign; else delete table.foreign_keys;
    table.policy = Object.fromEntries(Object.entries(table.policy).map(([key, value]) => [key, key === 'mode' ? value : verbOf[value]]));
    if (Object.values(table.policy).some(v => v === undefined)) throw new Error(`${name}: unmapped verb`);
    manifest.tables[name] = table;
  }
  profiles.push({ manifest_version: manifest.version, manifest_sha256: digest(manifest), install_from: [{ manifest_version: base.version, manifest_sha256: expected }], manifest });
}
const artifact = {
  contract: 'org.ambulando.typed-inbox.v1',
  // Exact channel grants the Inbox channel must have: nothing else may appear (checked before every use).
  channel_grants: {
    owner: ['channel.read', 'channel.write', 'channel.manage', 'channel.grants.read', 'channel.grants.manage'],
    // channel.grants.read lets the agent verify that nobody else can reach the channel before it works; it grants no authority to change anything.
    chief_of_staff: ['channel.read', 'comment.create', 'channel.grants.read'],
  },
  tables: inboxTables,
  profiles,
};
await writeFile(resolve(root, 'core/src/main/resources/app-schema/ambulando-typed-inbox-v1.json'), JSON.stringify(artifact, null, 1) + '\n');
console.log(profiles.map(p => `${p.manifest_version} ${p.manifest_sha256}`).join('\n'));
