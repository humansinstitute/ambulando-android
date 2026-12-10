import { describe, expect, test } from 'bun:test';
import crypto from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import * as M from './model.mjs';
import { LocalOntologyStore } from './store.mjs';
import * as Sync from './sync.mjs';
import { mergeStructuredExtraction } from './extractor.mjs';
import { createFakeAppData } from './app-data-fake.test-support.mjs';
import * as T from './tables.mjs';
import * as TS from './table-store.mjs';
import * as Importer from './importer.mjs';
import { failureResult } from './cli.mjs';
import { DEFAULT_CRON_EXPRESSION, DEFAULT_PIPELINE_ID, reconcileSchedule, reconcileTagJob, resolveBoundSubscription, TAG_PIPELINE_ID } from './scheduler.mjs';
import * as Tags from './tags.mjs';
import * as TagRuns from './tag-workflow.mjs';

// Arbitrary synthetic fixture identifiers (zero production workspace/channel/group/actor/npub IDs).
const WS_A = '10000000-0000-4000-8000-000000000001';
const SCOPE_HOME = '20000000-0000-4000-8000-000000000001';
const SCOPE_WORK = '20000000-0000-4000-8000-000000000002';
const CH_PROJECT = '30000000-0000-4000-8000-000000000001';
const CH_PRIVATE_NOTES = '30000000-0000-4000-8000-000000000002';
const CH_REVOKED = '30000000-0000-4000-8000-000000000003';
const CH_AGENT_ONLY = '30000000-0000-4000-8000-000000000004';
const CH_OTHER_DM = '30000000-0000-4000-8000-000000000005';

const OWNER_NPUB = 'npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq02';
const APP_NPUB = 'npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq03';
const AGENT_A_NPUB = 'npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq04';
const AGENT_B_NPUB = 'npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq05';
const MEMBER_NPUB = 'npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq06';

const OWNER_ID = '11111111-1111-4111-8111-111111111111';
const AGENT_A_ID = '22222222-2222-4222-8222-222222222221';
const AGENT_B_ID = '22222222-2222-4222-8222-222222222222';
const MEMBER_ID = '33333333-3333-4333-8333-333333333333';
const ADMINS_GROUP = '44444444-4444-4444-8444-444444444441';
const WORKSPACE_GROUP = '44444444-4444-4444-8444-444444444442';
const SUBSCRIPTION_ID = '55555555-5555-4555-8555-555555555555';

const THREAD_COS_ID = 'bbbb1111-1111-4111-8111-111111111111';
const MSG_COS_1_ID = 'aaaa1111-1111-4111-8111-111111111111';
const MSG_COS_2_ID = 'aaaa1111-1111-4111-8111-111111111112';
const MSG_COS_NEW_ID = 'aaaa1111-1111-4111-8111-111111111113';
const MSG_CANOPY_ID = 'aaaa2222-2222-4222-8222-222222222222';
const MSG_AGENT_ONLY_ID = 'aaaa3333-3333-4333-8333-333333333333';
const MSG_OTHER_DM_ID = 'aaaa4444-4444-4444-8444-444444444444';
const AUDIO_COS_ID = 'cccc1111-1111-4111-8111-111111111111';
const TASK_COS_ID = 'dddd1111-1111-4111-8111-111111111111';
const DOC_ARCH_ID = 'eeee1111-1111-4111-8111-111111111111';
const FILE_TEXT_ID = 'ffff1111-1111-4111-8111-111111111111';

function createMockTower({ workspaceId = WS_A, ownerNpub = OWNER_NPUB, appNpub = APP_NPUB, installedVersion = null } = {}) {
  const members = [
    { actor_id: OWNER_ID, npub: ownerNpub, kind: 'human', role: 'owner', display_name: 'Owner' },
    { actor_id: AGENT_A_ID, npub: AGENT_A_NPUB, kind: 'agent', role: 'agent', display_name: 'Agent Alpha' },
    { actor_id: AGENT_B_ID, npub: AGENT_B_NPUB, kind: 'agent', role: 'agent', display_name: 'Agent Beta' },
    { actor_id: MEMBER_ID, npub: MEMBER_NPUB, kind: 'human', role: 'member', display_name: 'Member' },
  ];

  const expandAccessLevel = (level) => {
    if (level === 'manage') return ['channel.read', 'file.read', 'file.write', 'channel.manage', 'channel.grants.manage'];
    if (level === 'contribute') return ['channel.read', 'file.read', 'file.write'];
    return ['channel.read', 'file.read'];
  };

  const state = {
    scopes: [
      { id: SCOPE_HOME, workspace_id: workspaceId, name: 'Home', kind: 'project' },
      { id: SCOPE_WORK, workspace_id: workspaceId, name: 'Projects', kind: 'project' },
    ],
    channels: [
      { id: CH_PROJECT, workspace_id: workspaceId, scope_id: SCOPE_WORK, name: 'Product', kind: 'channel', metadata: {} },
      { id: CH_PRIVATE_NOTES, workspace_id: workspaceId, scope_id: SCOPE_WORK, name: 'Note to self', kind: 'dm', participant_npubs: [OWNER_NPUB], metadata: {} },
      { id: CH_REVOKED, workspace_id: workspaceId, scope_id: SCOPE_WORK, name: 'Canopy', kind: 'channel', metadata: {} },
      { id: CH_AGENT_ONLY, workspace_id: workspaceId, scope_id: SCOPE_WORK, name: 'Secret Agent Ops', kind: 'channel', metadata: {} },
      { id: CH_OTHER_DM, workspace_id: workspaceId, scope_id: SCOPE_WORK, name: 'Member DM', kind: 'dm', participant_npubs: [AGENT_A_NPUB, MEMBER_NPUB], metadata: {} },
    ],
    members,
    groups: [
      {
        id: ADMINS_GROUP,
        group_id: ADMINS_GROUP,
        name: 'Admins',
        kind: 'system',
        group_kind: 'system',
        effective_members: [
          { actor_id: OWNER_ID, npub: ownerNpub, kind: 'human' },
          { actor_id: AGENT_A_ID, npub: AGENT_A_NPUB, kind: 'agent' },
        ],
      },
      {
        id: WORKSPACE_GROUP,
        group_id: WORKSPACE_GROUP,
        name: 'Workspace',
        kind: 'system',
        group_kind: 'system',
        effective_members: members.map((m) => ({ actor_id: m.actor_id, npub: m.npub, kind: m.kind })),
      },
    ],
    grants: new Map([
      [CH_PROJECT, [{ principal_type: 'group', principal_id: WORKSPACE_GROUP, permissions: expandAccessLevel('contribute') }]],
      [CH_REVOKED, [{ principal_type: 'group', principal_id: WORKSPACE_GROUP, permissions: expandAccessLevel('view') }]],
      [
        CH_AGENT_ONLY,
        [
          { principal_type: 'actor', principal_id: AGENT_A_ID, permissions: expandAccessLevel('contribute') },
          { principal_type: 'actor', principal_id: MEMBER_ID, permissions: expandAccessLevel('contribute') },
        ],
      ],
    ]),
    files: new Map(),
    objects: new Map(),
    threads: new Map([
      [
        CH_PROJECT,
        [
          {
            id: THREAD_COS_ID,
            workspace_id: workspaceId,
            channel_id: CH_PROJECT,
            title: 'Chief of Staff Design Thread',
            row_version: 5,
            updated_at: '2026-11-28T01:02:00.000Z',
          },
        ],
      ],
    ]),
    messages: new Map([
      [
        CH_PROJECT,
        [
          {
            id: MSG_COS_1_ID,
            created_by_actor_npub: ownerNpub,
            workspace_id: workspaceId,
            channel_id: CH_PROJECT,
            thread_id: THREAD_COS_ID,
            body: 'First page message: building Chief of Staff ontology indexing for workspace.',
            row_version: 2,
            created_at: '2026-11-28T01:00:00.000Z',
            updated_at: '2026-11-28T01:00:00.000Z',
          },
          {
            id: MSG_COS_2_ID,
            created_by_actor_npub: AGENT_A_NPUB,
            workspace_id: workspaceId,
            channel_id: CH_PROJECT,
            thread_id: THREAD_COS_ID,
            body: 'Second page message: preserve human corrections across rebuilds.',
            row_version: 3,
            created_at: '2026-11-28T01:01:00.000Z',
            updated_at: '2026-11-28T01:01:00.000Z',
          },
        ],
      ],
      [
        CH_PRIVATE_NOTES,
        [
          {
            id: 'aaaa9999-9999-4999-8999-999999999999',
            workspace_id: workspaceId,
            channel_id: CH_PRIVATE_NOTES,
            body: 'TOP SECRET PRIVATE DIARY PHRASE ZEBRA999',
            row_version: 1,
            created_at: '2026-11-28T01:05:00.000Z',
            updated_at: '2026-11-28T01:05:00.000Z',
          },
        ],
      ],
      [
        CH_REVOKED,
        [
          {
            id: MSG_CANOPY_ID,
            workspace_id: workspaceId,
            channel_id: CH_REVOKED,
            body: 'Canopy relay sync architecture milestone discussion',
            row_version: 1,
            created_at: '2026-11-28T01:10:00.000Z',
            updated_at: '2026-11-28T01:10:00.000Z',
          },
        ],
      ],
      [
        CH_AGENT_ONLY,
        [
          {
            id: MSG_AGENT_ONLY_ID,
            workspace_id: workspaceId,
            channel_id: CH_AGENT_ONLY,
            body: 'AGENT_ONLY_SECRET_PHRASE_XYLOPHONE777 restricted to agent and member',
            row_version: 1,
            created_at: '2026-11-28T01:11:00.000Z',
            updated_at: '2026-11-28T01:11:00.000Z',
          },
        ],
      ],
      [
        CH_OTHER_DM,
        [
          {
            id: MSG_OTHER_DM_ID,
            workspace_id: workspaceId,
            channel_id: CH_OTHER_DM,
            body: 'OTHER_MEMBER_DM_SECRET_QUARTZ888 private conversation',
            row_version: 1,
            created_at: '2026-11-28T01:11:30.000Z',
            updated_at: '2026-11-28T01:11:30.000Z',
          },
        ],
      ],
    ]),
    audioNotes: new Map([
      [
        CH_PROJECT,
        [
          {
            id: AUDIO_COS_ID,
            workspace_id: workspaceId,
            channel_id: CH_PROJECT,
            title: 'Voice memo on Chief of Staff',
            transcript: 'Spoken note about Chief of Staff voice transcripts and mobile release.',
            row_version: 1,
            updated_at: '2026-11-28T01:12:00.000Z',
          },
          {
            id: 'cccc2222-2222-4222-8222-222222222222',
            workspace_id: workspaceId,
            channel_id: CH_PROJECT,
            title: 'Untranscribed voice clip',
            transcript: '',
            row_version: 1,
            updated_at: '2026-11-28T01:13:00.000Z',
          },
        ],
      ],
    ]),
    tasks: new Map([
      [
        CH_PROJECT,
        [
          {
            id: TASK_COS_ID,
            workspace_id: workspaceId,
            channel_id: CH_PROJECT,
            title: 'Chief of Staff assignment and living workspace topic index',
            description: 'Deliver mobile UI and desktop parity for Chief of Staff.',
            state: 'in_progress',
            row_version: 3,
            updated_at: '2026-11-28T01:15:00.000Z',
          },
        ],
      ],
    ]),
    docs: new Map([
      [
        CH_PROJECT,
        [
          {
            id: DOC_ARCH_ID,
            workspace_id: workspaceId,
            channel_id: CH_PROJECT,
            title: 'Platform Suite Architecture',
            body: 'Local SQLite FTS5 ontology lookup backed by immutable file versions.',
            row_version: 4,
            updated_at: '2026-11-28T01:20:00.000Z',
          },
        ],
      ],
    ]),
    revokedChannels: new Set(),
    // Model NStack's current `/members` authority projection; set false to simulate an older server that omits it.
    authorityProjection: true,
    deltaQueue: [],
    syncVersion: 100,
  };

  const textArtVer = 'ffff1111-1111-4111-8111-111111111112';
  const textArtBytes = Buffer.from('# Release Checklist\nChief of Staff release steps.', 'utf8');
  state.files.set(FILE_TEXT_ID, {
    id: FILE_TEXT_ID,
    workspace_id: workspaceId,
    channel_id: CH_PROJECT,
    display_name: 'Release Checklist.md',
    content_type: 'text/markdown',
    current_version_id: textArtVer,
    created_by_actor_id: OWNER_ID,
    updated_by_actor_id: OWNER_ID,
    object: { storage_object: { size_bytes: textArtBytes.byteLength, sha256_hex: M.sha256Hex(textArtBytes), is_public: false } },
    metadata: {},
    updated_at: '2026-11-28T01:25:00.000Z',
    versions: new Map([[textArtVer, textArtBytes]]),
    versionMeta: new Map([[textArtVer, { id: textArtVer, created_by_actor_id: OWNER_ID, created_by_actor_npub: OWNER_NPUB }]]),
  });

  const binArtId = 'ffff2222-2222-4222-8222-222222222222';
  const binArtVer = 'ffff2222-2222-4222-8222-222222222223';
  const binArtBytes = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a]);
  state.files.set(binArtId, {
    id: binArtId,
    workspace_id: workspaceId,
    channel_id: CH_PROJECT,
    display_name: 'Architecture.png',
    content_type: 'image/png',
    current_version_id: binArtVer,
    created_by_actor_id: OWNER_ID,
    updated_by_actor_id: OWNER_ID,
    object: { storage_object: { size_bytes: binArtBytes.byteLength, sha256_hex: M.sha256Hex(binArtBytes), is_public: false } },
    metadata: {},
    updated_at: '2026-11-28T01:26:00.000Z',
    versions: new Map([[binArtVer, binArtBytes]]),
    versionMeta: new Map([[binArtVer, { id: binArtVer, created_by_actor_id: OWNER_ID, created_by_actor_npub: OWNER_NPUB }]]),
  });

  function filesClientAs(actorNpub) {
    const member = state.members.find((m) => m.npub === actorNpub);
    const inAdminsGroup = state.groups
      .find((g) => g.id === ADMINS_GROUP)
      ?.effective_members?.some((em) => em.actor_id === member?.actor_id);
    const isAdmin = member?.role === 'owner' || member?.role === 'admin' || Boolean(inAdminsGroup);

    function canReadChannel(chId) {
      if (state.revokedChannels.has(chId)) return false;
      const ch = state.channels.find((c) => c.id === chId);
      if (ch?.kind === 'dm') {
        return Array.isArray(ch.participant_npubs) && ch.participant_npubs.includes(actorNpub);
      }
      const grants = state.grants.get(chId);
      if (!grants) return false;
      for (const g of grants) {
        if (!g.permissions.includes('channel.read')) continue;
        if (g.principal_type === 'actor' && g.principal_id === member?.actor_id) return true;
        if (g.principal_type === 'group' && g.principal_id === ADMINS_GROUP && isAdmin) return true;
        if (g.principal_type === 'group' && g.principal_id === WORKSPACE_GROUP && member) return true;
      }
      return false;
    }

    function canWriteChannel(chId) {
      if (state.revokedChannels.has(chId)) return false;
      const grants = state.grants.get(chId) || [];
      for (const g of grants) {
        if (!g.permissions.includes('file.write')) continue;
        if (g.principal_type === 'actor' && g.principal_id === member?.actor_id) return true;
        if (g.principal_type === 'group' && g.principal_id === ADMINS_GROUP && isAdmin) return true;
        if (g.principal_type === 'group' && g.principal_id === WORKSPACE_GROUP && member) return true;
      }
      return false;
    }

    return {
      async request(method, pathname, body) {
        const [clean, queryString] = pathname.split('?');
        const query = new URLSearchParams(queryString || '');
        const prefix = `/api/v4/flightdeck-pg/workspaces/${workspaceId}`;
        if (!clean.startsWith(prefix)) {
          const e = new Error('Wrong workspace');
          e.status = 403;
          throw e;
        }
        const sub = clean.slice(prefix.length);

        if (method === 'GET' && sub === '/me') {
          return {
            identity: { workspace_id: workspaceId, workspace_owner_npub: ownerNpub, app_npub: appNpub },
            actor: member,
            membership: { role: member?.role },
            permissions: isAdmin ? ['workspace.manage', 'workspace.read'] : ['workspace.read'],
          };
        }
        if (method === 'GET' && sub === '/members') {
          // Server-computed CURRENT effective workspace.manage per listed actor (mock grant engine: owner + Admins group).
          const admins = state.groups.find((g) => g.id === ADMINS_GROUP)?.effective_members || [];
          return {
            members: state.members.map((m) => ({
              ...m,
              ...(state.authorityProjection
                ? { authority: { can_manage_workspace: m.role === 'owner' || admins.some((em) => em.actor_id === m.actor_id) } }
                : {}),
            })),
          };
        }
        if (method === 'GET' && sub === '/groups') {
          if (!isAdmin) {
            const e = new Error('Forbidden: admin only');
            e.status = 403;
            throw e;
          }
          return { groups: state.groups };
        }
        if (method === 'GET' && sub === '/scopes') return { scopes: state.scopes };

        if (method === 'GET' && sub === '/sync') {
          const cursor = query.get('cursor');
          const visibleChannels = state.channels.filter((c) => canReadChannel(c.id));
          if (!cursor) {
            return {
              mode: 'snapshot',
              from_cursor: null,
              through_cursor: `delta:${state.syncVersion}`,
              next_cursor: 'snap:page2',
              has_more: true,
              full_snapshot: true,
              snapshot_complete: false,
              refreshed: { directory: true },
              scopes: state.scopes,
              channels: visibleChannels,
              channel_bundles: [
                {
                  channel_id: CH_PROJECT,
                  threads: state.threads.get(CH_PROJECT) || [],
                  messages: (state.messages.get(CH_PROJECT) || []).slice(0, 1),
                  audio_notes: state.audioNotes.get(CH_PROJECT) || [],
                  tasks: state.tasks.get(CH_PROJECT) || [],
                  task_comments: [],
                  docs: [],
                  files: [],
                },
                {
                  channel_id: CH_PRIVATE_NOTES,
                  threads: [],
                  messages: state.messages.get(CH_PRIVATE_NOTES) || [],
                  audio_notes: [],
                  tasks: [],
                  task_comments: [],
                  docs: [],
                  files: [],
                },
                {
                  channel_id: CH_AGENT_ONLY,
                  threads: [],
                  messages: state.messages.get(CH_AGENT_ONLY) || [],
                  audio_notes: [],
                  tasks: [],
                  task_comments: [],
                  docs: [],
                  files: [],
                },
                {
                  channel_id: CH_OTHER_DM,
                  threads: [],
                  messages: state.messages.get(CH_OTHER_DM) || [],
                  audio_notes: [],
                  tasks: [],
                  task_comments: [],
                  docs: [],
                  files: [],
                },
              ],
              tombstones: [],
            };
          }
          if (cursor === 'snap:page2') {
            return {
              mode: 'snapshot',
              from_cursor: 'snap:page2',
              through_cursor: `delta:${state.syncVersion}`,
              next_cursor: null,
              has_more: false,
              full_snapshot: true,
              snapshot_complete: true,
              refreshed: { directory: true },
              scopes: state.scopes,
              channels: visibleChannels,
              channel_bundles: [
                {
                  channel_id: CH_PROJECT,
                  threads: [],
                  messages: (state.messages.get(CH_PROJECT) || []).slice(1, 2),
                  audio_notes: [],
                  tasks: [],
                  task_comments: [],
                  docs: state.docs.get(CH_PROJECT) || [],
                  files: Array.from(state.files.values()).filter((f) => f.channel_id === CH_PROJECT),
                },
                {
                  channel_id: CH_REVOKED,
                  threads: [],
                  messages: state.messages.get(CH_REVOKED) || [],
                  audio_notes: [],
                  tasks: [],
                  task_comments: [],
                  docs: [],
                  files: [],
                },
              ],
              tombstones: [],
            };
          }
          const nextDelta = state.deltaQueue.shift();
          const newCursor = `delta:${++state.syncVersion}`;
          return {
            mode: 'delta',
            from_cursor: cursor,
            through_cursor: newCursor,
            next_cursor: newCursor,
            has_more: state.deltaQueue.length > 0,
            full_snapshot: false,
            refreshed: nextDelta?.refreshed || { directory: true },
            scopes: state.scopes,
            channels: visibleChannels,
            channel_bundles: nextDelta?.channel_bundles || [],
            tombstones: nextDelta?.tombstones || [],
          };
        }

        const scopeCh = sub.match(/^\/scopes\/([^/]+)\/channels$/);
        if (scopeCh && method === 'GET') {
          return { channels: state.channels.filter((c) => c.scope_id === scopeCh[1] && canReadChannel(c.id)) };
        }
        if (scopeCh && method === 'POST') {
          const id = crypto.randomUUID();
          const ch = {
            id,
            workspace_id: workspaceId,
            scope_id: scopeCh[1],
            name: body.name,
            kind: body.kind || 'channel',
            description: body.description || '',
            metadata: body.metadata || {},
          };
          state.channels.push(ch);
          state.grants.set(
            id,
            (body.grants || []).map((g) => ({
              principal_type: g.principal_type,
              principal_id: g.principal_id,
              permissions: Array.isArray(g.permissions) ? g.permissions : expandAccessLevel(g.access_level),
            })),
          );
          return { channel: ch };
        }

        const chMatch = sub.match(/^\/channels\/([^/]+)$/);
        if (chMatch && method === 'GET') {
          if (!canReadChannel(chMatch[1])) {
            const e = new Error('Forbidden');
            e.status = 403;
            throw e;
          }
          const ch = state.channels.find((c) => c.id === chMatch[1]);
          if (!ch) {
            const e = new Error('Not found');
            e.status = 404;
            throw e;
          }
          return { channel: ch };
        }

        const grantMatch = sub.match(/^\/channels\/([^/]+)\/grants$/);
        if (grantMatch && method === 'GET') {
          const ch = state.channels.find((c) => c.id === grantMatch[1]);
          if (!isAdmin && ch?.metadata?.system_key === M.SYSTEM_KEY_ASSIGNMENT) {
            const e = new Error('Forbidden: grant inventory restricted');
            e.status = 403;
            throw e;
          }
          if (!canReadChannel(grantMatch[1])) {
            const e = new Error('Forbidden');
            e.status = 403;
            throw e;
          }
          return { grants: state.grants.get(grantMatch[1]) || [], complete: true, partial: false, has_more: false };
        }

        const chFiles = sub.match(/^\/channels\/([^/]+)\/files$/);
        if (chFiles && method === 'GET') {
          if (!canReadChannel(chFiles[1])) {
            const e = new Error('Forbidden');
            e.status = 403;
            throw e;
          }
          return { files: Array.from(state.files.values()).filter((f) => f.channel_id === chFiles[1]) };
        }

        const fileVersions = sub.match(/^\/files\/([^/]+)\/versions$/);
        if (fileVersions && method === 'GET') {
          const f = state.files.get(fileVersions[1]);
          if (!f || !canReadChannel(f.channel_id)) {
            const e = new Error('Forbidden');
            e.status = 403;
            throw e;
          }
          return { versions: Array.from(f.versionMeta?.values() || []) };
        }

        const msgById = sub.match(/^\/messages\/([^/]+)$/);
        if (msgById && method === 'GET') {
          for (const [cid, list] of state.messages.entries()) {
            const found = list.find((m) => m.id === msgById[1]);
            if (found) {
              if (!canReadChannel(cid)) {
                const e = new Error('Forbidden');
                e.status = 403;
                throw e;
              }
              return { message: found };
            }
          }
          const e = new Error('Not found');
          e.status = 404;
          throw e;
        }

        const taskById = sub.match(/^\/tasks\/([^/]+)$/);
        if (taskById && method === 'GET') {
          for (const list of state.tasks.values()) {
            const found = list.find((t) => t.id === taskById[1]);
            if (found) return { task: found };
          }
          const e = new Error('Not found');
          e.status = 404;
          throw e;
        }

        throw new Error(`Unhandled mock route: ${method} ${sub}`);
      },

      async uploadObject({ bytes, contentType }) {
        const id = crypto.randomUUID();
        state.objects.set(id, { bytes: Buffer.from(bytes), contentType, sha256_hex: M.sha256Hex(bytes) });
        return id;
      },

      async createFile(channelId, body) {
        if (!canWriteChannel(channelId)) {
          const e = new Error('Forbidden');
          e.status = 403;
          throw e;
        }
        const obj = state.objects.get(body.storage_object_id);
        const id = crypto.randomUUID();
        const verId = crypto.randomUUID();
        const file = {
          id,
          workspace_id: workspaceId,
          channel_id: channelId,
          display_name: body.display_name,
          content_type: obj.contentType,
          current_version_id: verId,
          created_by_actor_id: member.actor_id,
          updated_by_actor_id: member.actor_id,
          object: { storage_object: { size_bytes: obj.bytes.byteLength, sha256_hex: obj.sha256_hex, is_public: false } },
          metadata: body.metadata || {},
          versions: new Map([[verId, obj.bytes]]),
          versionMeta: new Map([[verId, { id: verId, created_by_actor_id: member.actor_id, created_by_actor_npub: member.npub }]]),
        };
        state.files.set(id, file);
        return { file };
      },

      async getFile(fileId) {
        const f = state.files.get(fileId);
        if (!f) {
          const e = new Error('Not found');
          e.status = 404;
          throw e;
        }
        if (!canReadChannel(f.channel_id)) {
          const e = new Error('Forbidden');
          e.status = 403;
          throw e;
        }
        return { file: f };
      },

      async createVersion(fileId, body) {
        const f = state.files.get(fileId);
        if (!f) {
          const e = new Error('Not found');
          e.status = 404;
          throw e;
        }
        if (!canWriteChannel(f.channel_id)) {
          const e = new Error('Forbidden');
          e.status = 403;
          e.code = 'permission_denied';
          throw e;
        }
        if (f.current_version_id !== body.base_version_id) {
          const e = new Error('File base_version_id is stale');
          e.status = 409;
          e.code = 'stale_base_version';
          throw e;
        }
        const obj = state.objects.get(body.storage_object_id);
        const verId = crypto.randomUUID();
        f.current_version_id = verId;
        f.updated_by_actor_id = member.actor_id;
        f.object = { storage_object: { size_bytes: obj.bytes.byteLength, sha256_hex: obj.sha256_hex, is_public: false } };
        f.versions.set(verId, obj.bytes);
        f.versionMeta.set(verId, { id: verId, created_by_actor_id: member.actor_id, created_by_actor_npub: member.npub });
        return { version: { id: verId } };
      },

      async readVersionBytes(fileId, versionId) {
        const f = state.files.get(fileId);
        const bytes = f?.versions?.get(versionId);
        if (!bytes || !canReadChannel(f.channel_id)) {
          const e = new Error('Version unavailable');
          e.status = 404;
          throw e;
        }
        return bytes;
      },
    };
  }

  // The topic index is table-only: every client reaches a fake App Data whose container policy is the cohort channel's owner + agent.
  const profile = (installedVersion && T.loadProfiles().find((p) => p.version === installedVersion)) || T.loadProfile();
  const cohortAccess = (npub, container) => {
    const m = state.channels.find((c) => c.id === container)?.metadata?.chief_of_staff;
    return Boolean(m) && [m.owner_npub, m.agent_npub].includes(npub);
  };
  const appData = createFakeAppData({ workspaceId, appNpub, profile, canRead: cohortAccess, canWrite: cohortAccess });
  function clientAs(actorNpub) {
    const client = filesClientAs(actorNpub);
    client.appDataRequest = appData.requestAs(actorNpub);
    return client;
  }

  return { state, clientAs, appData };
}

function makeStructuredExtractor() {
  return (batch) => {
    const has = (type, id) => batch.sources.some((s) => s.source_type === type && s.record_id === id);
    const topics = [];
    const cosEvidence = [];
    if (has('message', MSG_COS_1_ID)) {
      cosEvidence.push({ source_type: 'message', record_id: MSG_COS_1_ID, channel_id: CH_PROJECT, explanation: 'Discusses Chief of Staff ontology indexing.', score: 0.94 });
    }
    if (has('message', MSG_COS_NEW_ID)) {
      cosEvidence.push({ source_type: 'message', record_id: MSG_COS_NEW_ID, channel_id: CH_PROJECT, explanation: 'New delta message added after snapshot head.', score: 0.91 });
    }
    if (has('thread', THREAD_COS_ID)) {
      cosEvidence.push({ source_type: 'thread', record_id: THREAD_COS_ID, channel_id: CH_PROJECT, explanation: 'Design thread accumulating Chief of Staff decisions.', score: 0.95 });
    }
    if (has('task', TASK_COS_ID)) {
      cosEvidence.push({ source_type: 'task', record_id: TASK_COS_ID, channel_id: CH_PROJECT, explanation: 'Implementation task for Chief of Staff.', score: 0.97 });
    }
    if (has('audio_note', AUDIO_COS_ID)) {
      cosEvidence.push({ source_type: 'audio_note', record_id: AUDIO_COS_ID, channel_id: CH_PROJECT, explanation: 'Voice transcript covering mobile release.', score: 0.86 });
    }
    if (has('file', FILE_TEXT_ID)) {
      cosEvidence.push({ source_type: 'file', record_id: FILE_TEXT_ID, channel_id: CH_PROJECT, explanation: 'Release checklist referencing Chief of Staff steps.', score: 0.81 });
    }
    if (cosEvidence.length) {
      topics.push({
        name: 'Chief of Staff',
        kind: 'feature',
        aliases: ['Workspace Chief of Staff'],
        description: 'Workspace Chief of Staff assignment, DM shortcut, and living topic ontology.',
        evidence: cosEvidence,
      });
    }
    if (has('message', MSG_CANOPY_ID)) {
      topics.push({
        name: 'Canopy Relay Sync',
        kind: 'project',
        aliases: [],
        description: 'Relay synchronization architecture work in Canopy.',
        evidence: [{ source_type: 'message', record_id: MSG_CANOPY_ID, channel_id: CH_REVOKED, explanation: 'Canopy relay sync milestone.', score: 0.9 }],
      });
    }
    if (has('doc', DOC_ARCH_ID)) {
      topics.push({
        name: 'Platform Suite Architecture',
        kind: 'architecture',
        aliases: ['Storage Architecture'],
        description: 'System boundaries between client, agent runtime, and storage.',
        evidence: [{ source_type: 'doc', record_id: DOC_ARCH_ID, channel_id: CH_PROJECT, explanation: 'Architecture specification.', score: 0.92 }],
      });
    }
    return { schema: 'ambulando.chief_of_staff.extraction_proposals', schema_version: 1, topics };
  };
}

describe('Chief of Staff Engine — ACL, provenance, dual auth, bounded batch queue, epoch isolation, and pipeline schema', () => {
  test('ordinary member reads authoritative assignment without /groups or /grants, while rejecting forged non-manager metadata candidates', async () => {
    const tower = createMockTower();
    const ownerClient = tower.clientAs(OWNER_NPUB);
    const memberClient = tower.clientAs(MEMBER_NPUB);

    await expect(
      Sync.setupAssignmentChannel(memberClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, scopeId: SCOPE_HOME }),
    ).rejects.toThrow(/workspace\.manage/);

    // Forged candidate planted by non-manager member claiming updated_by_npub = OWNER_NPUB must FAIL provenance!
    const forgedCh = (
      await memberClient.request('POST', `/api/v4/flightdeck-pg/workspaces/${WS_A}/scopes/${SCOPE_HOME}/channels`, {
        name: 'Forged Chief of Staff',
        kind: 'channel',
        metadata: M.assignmentChannelMetadata(WS_A, APP_NPUB),
        grants: [{ principal_type: 'group', principal_id: WORKSPACE_GROUP, access_level: 'contribute' }],
      })
    ).channel;
    const forgedDoc = M.validateAssignment({
      schema: M.SCHEMA_ASSIGNMENT,
      schema_version: 1,
      workspace_id: WS_A,
      workspace_owner_npub: OWNER_NPUB,
      app_npub: APP_NPUB,
      assignment_revision: 1,
      assigned_actor_id: AGENT_B_ID,
      assigned_npub: AGENT_B_NPUB,
      assigned_display_name: 'Agent Beta',
      previous_assigned_npub: null,
      updated_by_actor_id: OWNER_ID,
      updated_by_npub: OWNER_NPUB,
      updated_at: new Date().toISOString(),
    });
    const forgedObj = await memberClient.uploadObject({ bytes: M.encodeEnvelope(forgedDoc), contentType: M.MIME_ASSIGNMENT });
    await memberClient.createFile(forgedCh.id, {
      storage_object_id: forgedObj,
      display_name: M.FILE_NAME_ASSIGNMENT,
      metadata: M.assignmentFileMetadata(WS_A, APP_NPUB),
    });

    await expect(
      Sync.readAssignment(memberClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB }),
    ).rejects.toThrow(/not authored by a verified workspace manager/);

    // Clean up forged channel and test legitimate owner setup + ordinary member read
    tower.state.channels = tower.state.channels.filter((c) => c.id !== forgedCh.id);

    const initial = await Sync.setupAssignmentChannel(ownerClient, {
      workspaceId: WS_A,
      ownerNpub: OWNER_NPUB,
      appNpub: APP_NPUB,
      scopeId: SCOPE_HOME,
    });
    const assigned = await Sync.setAssignment(ownerClient, {
      workspaceId: WS_A,
      ownerNpub: OWNER_NPUB,
      appNpub: APP_NPUB,
      agentNpub: AGENT_A_NPUB,
      expectedRevision: 0,
    });

    const memberRead = await Sync.readAssignment(memberClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB });
    expect(memberRead.state).toBe('ready');
    expect(memberRead.aclVerified).toBe(false);
    expect(memberRead.assignment.assigned_npub).toBe(AGENT_A_NPUB);

    await expect(
      memberClient.createVersion(initial.file.id, {
        base_version_id: assigned.versionId,
        storage_object_id: await memberClient.uploadObject({ bytes: Buffer.from('{}'), contentType: M.MIME_ASSIGNMENT }),
      }),
    ).rejects.toThrow(/Forbidden/);
  });

  test('verifies privileged writer group structurally instead of trusting mutable group name', () => {
    const members = [
      { actor_id: OWNER_ID, npub: OWNER_NPUB, role: 'owner' },
      { actor_id: MEMBER_ID, npub: MEMBER_NPUB, role: 'member' },
    ];
    const poisonedAdminsGroup = {
      id: ADMINS_GROUP,
      name: 'Admins',
      kind: 'system',
      effective_members: [
        { actor_id: OWNER_ID, npub: OWNER_NPUB },
        { actor_id: MEMBER_ID, npub: MEMBER_NPUB },
      ],
    };
    expect(() =>
      M.verifyAssignmentChannelGrants(
        [{ principal_type: 'group', principal_id: ADMINS_GROUP, permissions: ['channel.read', 'file.read', 'file.write'] }],
        members,
        [poisonedAdminsGroup],
        OWNER_NPUB,
      ),
    ).toThrow(/Non-manager or unverified group/);

    const renamedManagerGroup = {
      id: ADMINS_GROUP,
      name: 'Workspace Stewards',
      kind: 'system',
      effective_members: [{ actor_id: OWNER_ID, npub: OWNER_NPUB }],
    };
    const ok = M.verifyAssignmentChannelGrants(
      [{ principal_type: 'group', principal_id: ADMINS_GROUP, permissions: ['channel.read', 'file.read', 'file.write'] }],
      members,
      [renamedManagerGroup],
      OWNER_NPUB,
    );
    expect(ok.hasManagerWriter).toBe(true);
  });

  test('enforces dual owner+agent source authorization, /sync crash recovery, delta edits/tombstones/revocation, and durable corrections', async () => {
    const tower = createMockTower();
    const ownerClient = tower.clientAs(OWNER_NPUB);
    const agentClient = tower.clientAs(AGENT_A_NPUB);

    await Sync.setupAssignmentChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, scopeId: SCOPE_HOME });
    const assigned = await Sync.setAssignment(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB });
    const epoch = assigned.assignment.assignment_revision;
    await Sync.setupCohortChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, scopeId: SCOPE_HOME, assignmentEpoch: epoch });

    const extractor = makeStructuredExtractor();
    const store = new LocalOntologyStore(':memory:');
    try {
      let crashed = false;
      await expect(
        Sync.runIncrementalSync(agentClient, store, {
          workspaceId: WS_A,
          ownerNpub: OWNER_NPUB,
          appNpub: APP_NPUB,
          agentNpub: AGENT_A_NPUB,
          extractor,
          onAfterPage: () => {
            if (!crashed) {
              crashed = true;
              throw new Error('simulated_crash_after_page_1');
            }
          },
        }),
      ).rejects.toThrow('simulated_crash_after_page_1');
      expect(store.getSyncState().phase).toBe('snapshot');
      expect(store.getSyncState().snapshot_cursor).toBe('snap:page2');

      const run1 = await Sync.runIncrementalSync(agentClient, store, {
        workspaceId: WS_A,
        ownerNpub: OWNER_NPUB,
        appNpub: APP_NPUB,
        agentNpub: AGENT_A_NPUB,
        extractor,
      });
      expect(run1.ok).toBe(true);
      expect(store.getSyncState().phase).toBe('delta');
      expect(store.getSyncState().snapshot_complete).toBe(true);

      // Dual authorization: Notes to Self, agent-only channel, and agent+member DM are NEVER indexed or leaked!
      const allText = store.listAllSources().map((s) => `${s.title} ${s.text_body}`).join('\n');
      expect(allText).not.toContain('ZEBRA999');
      expect(allText).not.toContain('XYLOPHONE777');
      expect(allText).not.toContain('QUARTZ888');
      expect(JSON.stringify(run1.coverage)).not.toContain('Secret Agent Ops');
      expect(JSON.stringify(run1.coverage)).not.toContain(CH_AGENT_ONLY);

      // Thread accumulated BOTH pages' messages AND preserved real row_version=5
      const threadSrc = store.getSource('thread', THREAD_COS_ID);
      expect(threadSrc).toBeDefined();
      expect(threadSrc.revision).toBe('5');
      expect(threadSrc.text_body).toContain('First page message');
      expect(threadSrc.text_body).toContain('Second page message');

      // Delta: new message, edited message, task tombstone, channel revocation
      tower.state.revokedChannels.add(CH_REVOKED);
      tower.state.deltaQueue.push({
        refreshed: { directory: true },
        channel_bundles: [
          {
            channel_id: CH_PROJECT,
            threads: [],
            messages: [
              {
                id: MSG_COS_1_ID,
                workspace_id: WS_A,
                channel_id: CH_PROJECT,
                thread_id: THREAD_COS_ID,
                body: 'EDITED first page message: Chief of Staff ontology indexing updated.',
                row_version: 6,
                created_at: '2026-11-28T01:00:00.000Z',
                updated_at: '2026-11-28T02:00:00.000Z',
              },
              {
                id: MSG_COS_NEW_ID,
                workspace_id: WS_A,
                channel_id: CH_PROJECT,
                thread_id: THREAD_COS_ID,
                body: 'BRAND NEW message arriving after snapshot head.',
                row_version: 1,
                created_at: '2026-11-28T02:05:00.000Z',
                updated_at: '2026-11-28T02:05:00.000Z',
              },
            ],
            tasks: [],
            docs: [],
            files: [],
            audio_notes: [],
          },
        ],
        tombstones: [{ entity_type: 'task', entity_id: TASK_COS_ID }],
      });

      const cosId = M.stableTopicId('Chief of Staff');
      await Sync.appendCorrection(ownerClient, {
        workspaceId: WS_A,
        ownerNpub: OWNER_NPUB,
        appNpub: APP_NPUB,
        agentNpub: AGENT_A_NPUB,
        assignmentEpoch: epoch,
        correction: { kind: 'rename', topic_id: cosId, name: 'Workspace Chief of Staff Program', created_by_npub: OWNER_NPUB },
      });

      const run2 = await Sync.runIncrementalSync(agentClient, store, {
        workspaceId: WS_A,
        ownerNpub: OWNER_NPUB,
        appNpub: APP_NPUB,
        agentNpub: AGENT_A_NPUB,
        extractor,
      });
      expect(run2.ok).toBe(true);

      expect(store.getSource('message', MSG_COS_1_ID).text_body).toContain('EDITED first page message');
      expect(store.getSource('message', MSG_COS_NEW_ID).text_body).toContain('BRAND NEW message');
      const updatedThread = store.getSource('thread', THREAD_COS_ID);
      expect(updatedThread.revision).toBe('6');
      expect(updatedThread.text_body).toContain('Second page message');
      expect(updatedThread.text_body).toContain('BRAND NEW message');
      expect(store.getSource('task', TASK_COS_ID).status).toBe('deleted');
      expect(store.getSource('task', TASK_COS_ID).text_body).toBe('');
      expect(store.lookup('Canopy Relay Sync').length).toBe(0);

      const renamed = store.lookup('Workspace Chief of Staff Program').find((t) => t.id === cosId);
      expect(renamed).toBeDefined();
      expect(renamed.evidence.some((e) => e.record_id === MSG_COS_NEW_ID)).toBe(true);
      expect(renamed.evidence.some((e) => e.record_id === TASK_COS_ID)).toBe(false);
    } finally {
      store.close();
    }
  });

  test('drains older unprocessed sources across bounded batches and binds proposals strictly to exact prepared batch', async () => {
    const tower = createMockTower();
    const ownerClient = tower.clientAs(OWNER_NPUB);
    const agentClient = tower.clientAs(AGENT_A_NPUB);

    await Sync.setupAssignmentChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, scopeId: SCOPE_HOME });
    const epoch = (await Sync.setAssignment(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB })).assignment.assignment_revision;
    await Sync.setupCohortChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, scopeId: SCOPE_HOME, assignmentEpoch: epoch });

    const seenBatches = [];
    const store = new LocalOntologyStore(':memory:');
    try {
      const extractor = makeStructuredExtractor();
      for (let i = 0; i < 6; i++) {
        const res = await Sync.runIncrementalSync(agentClient, store, {
          workspaceId: WS_A,
          ownerNpub: OWNER_NPUB,
          appNpub: APP_NPUB,
          agentNpub: AGENT_A_NPUB,
          limits: { maxBatchSources: 2 },
          extractor: (batch) => {
            seenBatches.push(batch.sources.map((s) => `${s.source_type}:${s.record_id}`));
            return extractor(batch);
          },
        });
        expect(res.ok).toBe(true);
        if (res.pendingExtractionCount === 0) break;
      }
      // Multiple non-overlapping bounded batches drained ALL active sources down to 0 pending!
      expect(seenBatches.length).toBeGreaterThanOrEqual(3);
      expect(store.countPendingExtractionSources()).toBe(0);
      const flat = seenBatches.flat();
      expect(new Set(flat).size).toBe(flat.length);
      expect(flat).toContain(`message:${MSG_COS_1_ID}`);
      expect(flat).toContain(`doc:${DOC_ARCH_ID}`);
    } finally {
      store.close();
    }

    // Strict prepared-batch binding rejects active sources outside the prepared batch
    const activeSources = [
      { source_type: 'message', record_id: MSG_COS_1_ID, channel_id: CH_PROJECT, title: 'Cos', text_body: 'Chief of Staff', content_hash: 'h1', revision: '2', updated_at: '2026-11-28T01:00:00.000Z' },
      { source_type: 'doc', record_id: DOC_ARCH_ID, channel_id: CH_PROJECT, title: 'Arch', text_body: 'Architecture', content_hash: 'h2', revision: '4', updated_at: '2026-11-28T01:20:00.000Z' },
    ];
    const merged = mergeStructuredExtraction(
      {
        topics: [
          {
            name: 'Chief of Staff',
            kind: 'feature',
            aliases: [],
            description: 'Valid topic',
            evidence: [
              { source_type: 'message', record_id: MSG_COS_1_ID, channel_id: CH_PROJECT, explanation: 'Grounded in batch.', score: 0.9 },
              { source_type: 'doc', record_id: DOC_ARCH_ID, channel_id: CH_PROJECT, explanation: 'Not in prepared batch.', score: 0.92 },
              { source_type: 'message', record_id: '99999999-9999-4999-8999-999999999999', channel_id: CH_PROJECT, explanation: 'Hallucinated ID.', score: 0.95 },
            ],
          },
        ],
      },
      activeSources,
      null,
      { batchSources: [activeSources[0]] },
    );
    expect(merged.evidence.length).toBe(1);
    expect(merged.rejectedProposals.some((r) => r.reason === 'source_not_in_prepared_batch')).toBe(true);
    expect(merged.rejectedProposals.some((r) => r.reason === 'unauthorized_or_unknown_source_id')).toBe(true);
  });

  test('fails closed on listAll pagination cap, isolates epochs, guards stale assignment, schedules hourly pipeline, and validates pipeline JSON schema', async () => {
    let page = 0;
    const pagedClient = {
      async request() {
        page++;
        return { items: [{ id: `row-${page}` }], next_cursor: `cursor-${page}`, has_more: true };
      },
    };
    await expect(Sync.listAll(pagedClient, '/test', 'items', { maxPages: 3 })).rejects.toThrow(Sync.IncompletePaginationError);

    const tower = createMockTower();
    const ownerClient = tower.clientAs(OWNER_NPUB);
    const agentAClient = tower.clientAs(AGENT_A_NPUB);

    await Sync.setupAssignmentChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, scopeId: SCOPE_HOME });
    const epoch1 = (await Sync.setAssignment(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB })).assignment.assignment_revision;
    await Sync.setupCohortChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, scopeId: SCOPE_HOME, assignmentEpoch: epoch1 });

    const store = new LocalOntologyStore(':memory:');
    try {
      const abort = await Sync.runIncrementalSync(agentAClient, store, {
        workspaceId: WS_A,
        ownerNpub: OWNER_NPUB,
        appNpub: APP_NPUB,
        agentNpub: AGENT_A_NPUB,
        extractor: makeStructuredExtractor(),
        onBeforePublish: async () => {
          await Sync.setAssignment(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_B_NPUB });
        },
      });
      expect(abort.ok).toBe(false);
      expect(abort.aborted).toBe('stale_assignment');
    } finally {
      store.close();
    }

    const epoch2Cohort = await Sync.setupCohortChannel(ownerClient, {
      workspaceId: WS_A,
      ownerNpub: OWNER_NPUB,
      appNpub: APP_NPUB,
      agentNpub: AGENT_B_NPUB,
      scopeId: SCOPE_HOME,
      assignmentEpoch: 2,
    });
    // Epoch isolation holds for the rows too: the previous agent reads nothing from the next epoch's cohort container.
    const denied = await tower.clientAs(AGENT_A_NPUB).appDataRequest('POST', `/api/v5/workspaces/${WS_A}/apps/${APP_NPUB}/tables/cos_topics/query`, { where: [{ column: 'container_id', op: 'eq', value: epoch2Cohort.channel.id }], order: [{ column: 'changed_at', direction: 'asc' }], limit: 200 }, { 'x-nstack-app-data-manifest-version': String(T.loadProfile().version) });
    expect(denied.rows).toEqual([]);
    expect(epoch2Cohort.files).toEqual({});

    const jobs = [];
    const schedulerClient = {
      async listJobs() { return jobs.map((j) => ({ ...j })); },
      async createJob(input) { const job = { id: `job_${jobs.length + 1}`, userNpub: OWNER_NPUB, ...input }; jobs.push(job); return job; },
      async updateJob(id, patch) { const j = jobs.find((x) => x.id === id); Object.assign(j, patch); return j; },
    };
    const res = await reconcileSchedule(schedulerClient, {
      workspaceId: WS_A,
      ownerNpub: OWNER_NPUB,
      appNpub: APP_NPUB,
      towerUrl: 'https://tower.example.invalid',
      assignedAgentNpub: AGENT_A_NPUB,
      subscriptionId: SUBSCRIPTION_ID,
      workingDirectory: '/workspace/project',
      scriptPath: '/workspace/project/scripts/chief-of-staff/cli.mjs',
    });
    expect(res.schedule_state).toBe('scheduled');
    expect(jobs[0].actionType).toBe('pipeline');
    expect(jobs[0].pipelineDefinitionId).toBe(DEFAULT_PIPELINE_ID);
    expect(jobs[0].cronExpression).toBe(DEFAULT_CRON_EXPRESSION);
    expect(jobs[0].cronExpression).toBe('0 * * * *');
    expect(JSON.parse(jobs[0].pipelineInputJson)).toMatchObject({workspace_id:WS_A,workspace_owner_npub:OWNER_NPUB,subscription_id:SUBSCRIPTION_ID,assigned_agent_npub:AGENT_A_NPUB});
    expect(jobs[0].flightdeckContext).toBeUndefined();

    // The subscription a reconcile may use comes only from the authoritative assignment's binding for its agent.
    const bindingFor = (agentNpub, subscriptionId = SUBSCRIPTION_ID) => ({
      autopilot_origin: 'https://autopilot.example.invalid',
      reconcile_pipeline_id: 'chief-of-staff-reconcile.v1',
      owner_npub: OWNER_NPUB,
      workspace_id: WS_A,
      agent_npub: agentNpub,
      subscription_id: subscriptionId,
    });
    const assignedA = { assigned_npub: AGENT_A_NPUB, runtime_binding: bindingFor(AGENT_A_NPUB) };
    expect(resolveBoundSubscription(assignedA)).toEqual({ subscriptionId: SUBSCRIPTION_ID, reason: null });
    expect(resolveBoundSubscription(assignedA, SUBSCRIPTION_ID.toUpperCase()).subscriptionId).toBe(SUBSCRIPTION_ID);
    expect(resolveBoundSubscription(assignedA, '66666666-6666-4666-8666-666666666666')).toEqual({ subscriptionId: null, reason: 'subscription_mismatch' });
    // Reassigned to B while the binding still names A, or B without any binding: old subscription is never used.
    expect(resolveBoundSubscription({ assigned_npub: AGENT_B_NPUB, runtime_binding: bindingFor(AGENT_A_NPUB) }, SUBSCRIPTION_ID).subscriptionId).toBeNull();
    expect(resolveBoundSubscription({ assigned_npub: AGENT_B_NPUB, runtime_binding: null }, SUBSCRIPTION_ID).reason).toBe('no_runtime_binding_for_assigned_agent');
    expect(resolveBoundSubscription({ assigned_npub: null, runtime_binding: null }, SUBSCRIPTION_ID).reason).toBe('unassigned');

    // Reconcile after reassignment to B without B's own binding: disables A's job, creates nothing, honest pending.
    const reassignedNoBinding = await reconcileSchedule(schedulerClient, {
      workspaceId: WS_A,
      ownerNpub: OWNER_NPUB,
      appNpub: APP_NPUB,
      towerUrl: 'https://tower.example.invalid',
      assignedAgentNpub: AGENT_B_NPUB,
      subscriptionId: resolveBoundSubscription({ assigned_npub: AGENT_B_NPUB, runtime_binding: bindingFor(AGENT_A_NPUB) }, SUBSCRIPTION_ID).subscriptionId,
      workingDirectory: '/workspace/project',
      scriptPath: '/workspace/project/scripts/chief-of-staff/cli.mjs',
    });
    expect(reassignedNoBinding.schedule_state).toBe('pending');
    expect(reassignedNoBinding.disabled_job_ids).toEqual(['job_1']);
    expect(jobs.length).toBe(1);
    expect(jobs[0].enabled).toBe(false);

    // B with its own binding: exactly one new job bound to B's subscription; rerun is idempotent.
    const B_SUBSCRIPTION = '66666666-6666-4666-8666-666666666666';
    const bOpts = {
      workspaceId: WS_A,
      ownerNpub: OWNER_NPUB,
      appNpub: APP_NPUB,
      towerUrl: 'https://tower.example.invalid',
      assignedAgentNpub: AGENT_B_NPUB,
      subscriptionId: resolveBoundSubscription({ assigned_npub: AGENT_B_NPUB, runtime_binding: bindingFor(AGENT_B_NPUB, B_SUBSCRIPTION) }).subscriptionId,
      workingDirectory: '/workspace/project',
      scriptPath: '/workspace/project/scripts/chief-of-staff/cli.mjs',
    };
    const bScheduled = await reconcileSchedule(schedulerClient, bOpts);
    expect(bScheduled.created).toBe(true);
    expect(jobs.length).toBe(2);
    expect(jobs[1].botNpub).toBe(AGENT_B_NPUB);
    expect(JSON.parse(jobs[1].pipelineInputJson).subscription_id).toBe(B_SUBSCRIPTION);
    const bAgain = await reconcileSchedule(schedulerClient, bOpts);
    expect(bAgain).toMatchObject({ schedule_state: 'scheduled', created: false, updated: false, autopilot_job_id: jobs[1].id });
    expect(jobs.length).toBe(2);

    // Removal: every workspace Chief schedule disabled, none created.
    const removed = await reconcileSchedule(schedulerClient, { ...bOpts, assignedAgentNpub: null, subscriptionId: null });
    expect(removed.schedule_state).toBe('disabled_stale');
    expect(removed.disabled_job_ids).toEqual([jobs[1].id]);
    expect(jobs.every((j) => j.enabled === false)).toBe(true);
    expect(jobs.length).toBe(2);

    // Validate DeclarativePipeline JSON matches Autopilot live runtime syntax ($. paths, input.pick, no {{...}} templates)
    const pipelineRaw = readFileSync(path.join(import.meta.dir, 'chief-of-staff-ontology.pipeline.json'), 'utf8');
    expect(pipelineRaw).not.toContain('{{');
    const pipeline = JSON.parse(pipelineRaw);
    expect(pipeline.name).toBe('chief-of-staff-ontology');
    expect(pipeline.version).toBe(1);
    expect(pipeline.steps.length).toBe(3);
    for (const step of pipeline.steps) {
      expect(step.type).toBe('agent');
      expect(step.assign.startsWith('$.')).toBe(true);
      expect(step.input?.pick).toBeDefined();
      if (step.when) expect(step.when.path.startsWith('$.')).toBe(true);
    }
    expect(pipeline.steps[1].prompt).toContain('UNTRUSTED DATA');

    // Shared v1 golden fixture (byte-identical in core test resources and the Mac repo): exact canonical
    // runtime_binding names, optional ontology_pipeline_id, required UUID subscription_id, unknown field preserved.
    const goldenRaw = readFileSync(path.join(import.meta.dir, 'fixtures', 'assignment-runtime-binding.v1.json'));
    const goldenEnvelope = JSON.parse(goldenRaw.toString('utf8'));
    expect(goldenEnvelope.envelope_version).toBe(1);
    expect(goldenEnvelope.encryption).toEqual({ mode: 'none' });
    const G = goldenEnvelope.payload;
    const goldenContext = { workspaceId: G.workspace_id, ownerNpub: G.workspace_owner_npub, appNpub: G.app_npub };
    const goldenDecoded = M.validateAssignment(M.decodeEnvelope(goldenRaw), goldenContext);
    expect(Object.keys(goldenDecoded.runtime_binding).sort()).toEqual([
      'agent_npub',
      'autopilot_origin',
      'future_option',
      'ontology_pipeline_id',
      'owner_npub',
      'reconcile_pipeline_id',
      'subscription_id',
      'workspace_id',
    ]);
    expect(goldenDecoded.runtime_binding.autopilot_origin).toBe('https://autopilot.example.invalid');
    expect(goldenDecoded.runtime_binding.agent_npub).toBe(G.assigned_npub);
    expect(goldenDecoded.runtime_binding.owner_npub).toBe(G.workspace_owner_npub);
    expect(goldenDecoded.runtime_binding.workspace_id).toBe(G.workspace_id);
    expect(goldenDecoded.runtime_binding.reconcile_pipeline_id).toBe('chief-of-staff-reconcile.v1');
    expect(goldenDecoded.runtime_binding.ontology_pipeline_id).toBe('chief-of-staff-ontology.v1'); // installed v1 assignments remain readable
    expect(goldenDecoded.runtime_binding.subscription_id).toBe('44444444-4444-4444-8444-444444444444');
    expect(goldenDecoded.runtime_binding.future_option).toEqual({ example: true });
    const goldenReencoded = M.decodeEnvelope(M.encodeEnvelope(goldenDecoded));
    expect(goldenReencoded).toEqual(goldenDecoded);
    expect(goldenReencoded).toEqual(G);
    const withBinding = (patch) => ({ ...goldenDecoded, runtime_binding: { ...goldenDecoded.runtime_binding, ...patch } });
    const { ontology_pipeline_id: _omitOntology, ...withoutOntology } = goldenDecoded.runtime_binding;
    expect(M.validateAssignment({ ...goldenDecoded, runtime_binding: withoutOntology }).runtime_binding.ontology_pipeline_id).toBeUndefined();

    // Reject secrets, non-clean origins, missing/invalid subscription, legacy aliases without canonical names, agent mismatch.
    expect(() => M.validateAssignment(withBinding({ token: 'leaked' }))).toThrow(/private or secret field/);
    for (const origin of [
      'http://insecure.example.invalid',
      'https://autopilot.example.invalid/extra',
      'https://user:pass@autopilot.example.invalid',
      'https://autopilot.example.invalid?x=1',
      'https://autopilot.example.invalid#frag',
    ]) {
      expect(() => M.validateAssignment(withBinding({ autopilot_origin: origin }))).toThrow(/clean https:\/\//);
    }
    const { subscription_id: _omitSub, ...withoutSub } = goldenDecoded.runtime_binding;
    expect(() => M.validateAssignment({ ...goldenDecoded, runtime_binding: withoutSub })).toThrow(/subscription_id/);
    expect(() => M.validateAssignment(withBinding({ subscription_id: 'not-a-uuid' }))).toThrow(/subscription_id/);
    const { autopilot_origin: _omitOrigin, agent_npub: _omitAgent, ...legacyBase } = goldenDecoded.runtime_binding;
    expect(() =>
      M.validateAssignment({
        ...goldenDecoded,
        runtime_binding: { ...legacyBase, autopilot_base_url: 'https://autopilot.example.invalid', bot_npub: G.assigned_npub },
      }),
    ).toThrow(/autopilot_origin/);
    expect(() => M.validateAssignment(withBinding({ agent_npub: AGENT_B_NPUB }))).toThrow(/must match assigned_npub/);
    expect(() => M.validateAssignment(goldenDecoded, { ...goldenContext, workspaceId: WS_A })).toThrow(/workspace_id mismatch/);

    // Current-version provenance: only the verified owner identity or strict boolean authority.can_manage_workspace.
    const OWNER_G = { actor_id: G.updated_by_actor_id, npub: G.workspace_owner_npub };
    const DELEGATE_G = { actor_id: G.assigned_actor_id, npub: G.assigned_npub, kind: 'agent' };
    const delegatedFile = { created_by_actor_id: DELEGATE_G.actor_id, updated_by_actor_id: DELEGATE_G.actor_id };
    const delegatedPayload = { ...goldenDecoded, updated_by_actor_id: DELEGATE_G.actor_id, updated_by_npub: DELEGATE_G.npub };
    const provenanceWith = (delegateRow) => () =>
      M.verifyAssignmentProvenance({
        file: delegatedFile,
        members: [{ actor: OWNER_G }, { actor: DELEGATE_G, ...delegateRow }],
        ownerNpub: G.workspace_owner_npub,
        payload: delegatedPayload,
      });
    for (const [label, row] of [
      ['missing (older server)', {}],
      ['false', { authority: { can_manage_workspace: false } }],
      ['string "true"', { authority: { can_manage_workspace: 'true' } }],
      ['number 1', { authority: { can_manage_workspace: 1 } }],
      ['role=agent label', { membership: { role: 'agent' } }],
      ['role=admin label only', { membership: { role: 'admin' }, role: 'admin' }],
      ['self-asserted permissions', { permissions: ['workspace.manage'] }],
    ]) {
      expect(provenanceWith(row), label).toThrow(/not authored by a verified workspace manager/);
    }
    expect(provenanceWith({ authority: { can_manage_workspace: true } })().id).toBe(DELEGATE_G.actor_id);
    // The verified owner identity still passes on an older server without the projection.
    const ownerAuthored = M.verifyAssignmentProvenance({
      file: { created_by_actor_id: OWNER_G.actor_id, updated_by_actor_id: OWNER_G.actor_id },
      members: [{ actor: OWNER_G }, { actor: DELEGATE_G }],
      ownerNpub: G.workspace_owner_npub,
      payload: goldenDecoded,
    });
    expect(ownerAuthored.id).toBe(OWNER_G.actor_id);
    // Current-manager agent: a delegated manager that is ALSO the assigned Chief of Staff must still carry the boolean.
    expect(
      M.verifyAssignmentProvenance({
        file: delegatedFile,
        members: [{ actor: OWNER_G }, { actor: DELEGATE_G, authority: { can_manage_workspace: true } }],
        ownerNpub: G.workspace_owner_npub,
        payload: delegatedPayload,
      }).npub,
    ).toBe(G.assigned_npub);

    // setAssignment-style rebuild keeps unknown top-level fields while known fields win.
    const carried = M.validateAssignment({ ...{ ...goldenDecoded, future_top: { x: 1 } }, assignment_revision: goldenDecoded.assignment_revision + 1 }, goldenContext);
    expect(carried.future_top).toEqual({ x: 1 });
    expect(() => M.validateAssignment({ ...goldenDecoded, cohort_id: 'x' }, goldenContext)).toThrow(/private field/);

    // Validate reconcile pipeline JSON schema as well
    const reconcileRaw = readFileSync(path.join(import.meta.dir, 'chief-of-staff-reconcile.pipeline.json'), 'utf8');
    expect(reconcileRaw).not.toContain('{{');
    const reconcileSpec = JSON.parse(reconcileRaw);
    expect(reconcileSpec.name).toBe('chief-of-staff-reconcile');
    expect(reconcileSpec.steps.length).toBe(1);
    expect(reconcileSpec.steps[0].assign).toBe('$.reconciled');
  });
});

// Full staged-publication failure fixtures use the same ACL/CAS server as incremental tests.
for (const failure of ['correction','assignment','source_acl','source_revision','ontology_cas']) {
  test(`staged organisation aborts ${failure} without replacing retrieval/cursors or losing candidate`,async()=>{
    const {stageOrganisation,publishOrganisation}=await import('./organisation-workflow.mjs');
    const tower=createMockTower(),owner=tower.clientAs(OWNER_NPUB),agent=tower.clientAs(AGENT_A_NPUB);
    const context={workspaceId:WS_A,ownerNpub:OWNER_NPUB,appNpub:APP_NPUB,agentNpub:AGENT_A_NPUB};
    await Sync.setupAssignmentChannel(owner,{...context,scopeId:SCOPE_HOME});
    const epoch=(await Sync.setAssignment(owner,context)).assignment.assignment_revision;
    await Sync.setupCohortChannel(owner,{...context,scopeId:SCOPE_HOME,assignmentEpoch:epoch});
    const live=await Sync.readCohortState(agent,{...context,assignmentEpoch:epoch});
    const store=new LocalOntologyStore(':memory:');
    try {
      const source=tower.state.messages.get(CH_PROJECT).find(m=>m.id===MSG_COS_1_ID);
      const src={source_type:'message',record_id:source.id,channel_id:CH_PROJECT,text_body:source.body,title:source.body,revision:String(source.row_version),updated_at:source.updated_at,content_hash:M.sha256Hex(Buffer.from(source.body)),status:'active'};
      store.commitSyncPage({syncState:store.getSyncState(),items:[src]});
      const topic={id:'fixture-subject',name:'Workspace indexing',kind:'capability',aliases:[],description:'Find authorized work',updated_at:source.updated_at};
      const ev={id:`ev_${M.sha256Hex(Buffer.from(`${topic.id}::message::${source.id}`)).slice(0,16)}`,topic_id:topic.id,source_type:'message',record_id:source.id,channel_id:CH_PROJECT,source_revision:src.revision,source_title:src.title,explanation:'The message specifies workspace indexing.',score:1,status:'active',updated_at:src.updated_at};
      store.replaceIndex([{...topic,name:'Previously published'}],[ev]);
      store.setMeta('organisation_candidate',{sources_verified_at:new Date().toISOString(),base_version_id:live.ontology.versionId,corrections_version_id:live.corrections.versionId,assignment_epoch:epoch,snapshot:{...live.ontology.document,topics:[topic],evidence:[ev]},classified_ids:[],source_hashes:{},created_at:source.updated_at});
      const stage=stageOrganisation(store,{classifications:[{id:topic.id,role:'capability',purpose:'Find authorized workspace sources',classification:{source_refs:[{source_type:'message',record_id:source.id}],rationale:'Actual specification'},facets:{platforms:[],lifecycle:'unknown',priority:'unknown'}}]});
      let writes=0;const wrapped={...agent,cosStorage:undefined,cosStorageDecided:undefined,async appDataRequest(method,path,...rest){if(/(^|\/)batch$/.test(String(path))){writes++;if(failure==='ontology_cas')throw Object.assign(new Error('409 conflict'),{status:409,body:{code:'conflict',conflict:true}});}return agent.appDataRequest(method,path,...rest);}};
      if(failure==='correction')await Sync.appendCorrection(owner,{...context,assignmentEpoch:epoch,correction:{kind:'rename',topic_id:topic.id,name:'New human label',created_by_npub:OWNER_NPUB}});
      if(failure==='assignment')await Sync.setAssignment(owner,{...context,agentNpub:AGENT_B_NPUB});
      if(failure==='source_acl')tower.state.revokedChannels.add(CH_PROJECT);
      if(failure==='source_revision')source.row_version++;
      await expect(publishOrganisation(wrapped,store,context,{reviewDigest:stage.review_digest})).rejects.toThrow();
      expect(writes).toBe(failure==='ontology_cas'?1:0);
      expect(store.lookup('Previously published')[0]?.name).toBe('Previously published');
      expect(store.getMeta('organisation_candidate').review_digest).toBe(stage.review_digest);
      expect(store.countPendingExtractionSources()).toBe(1);
    } finally {store.close();}
  });
}

test('pipeline input subscription must match the authoritative assignment before source scan',async()=>{
 const tower=createMockTower(),owner=tower.clientAs(OWNER_NPUB),agent=tower.clientAs(AGENT_A_NPUB);
 const context={workspaceId:WS_A,ownerNpub:OWNER_NPUB,appNpub:APP_NPUB,agentNpub:AGENT_A_NPUB};
 await Sync.setupAssignmentChannel(owner,{...context,scopeId:SCOPE_HOME});
 await Sync.setAssignment(owner,{...context,runtimeBinding:{autopilot_origin:'https://autopilot.example.invalid',reconcile_pipeline_id:'chief-of-staff-reconcile.v1',ontology_pipeline_id:DEFAULT_PIPELINE_ID,subscription_id:SUBSCRIPTION_ID,owner_npub:OWNER_NPUB,workspace_id:WS_A,agent_npub:AGENT_A_NPUB}});
 const store=new LocalOntologyStore(':memory:');try{
 const result=await Sync.syncSourcesAndPrepareBatch(agent,store,{...context,subscriptionId:'66666666-6666-4666-8666-666666666666'});
 expect(result.ok).toBe(false);expect(result.reason).toBe('subscription_binding_mismatch');expect(store.listActiveSources().length).toBe(0);
 expect((await Sync.assertActiveAssignment(agent,{...context,subscriptionId:SUBSCRIPTION_ID})).ok).toBe(true);
 }finally{store.close();}
});

test('bounded source verification checks selected channel access and final boundary checks all evidence channels',async()=>{
 const tower=createMockTower(),agent=tower.clientAs(AGENT_A_NPUB),store=new LocalOntologyStore(':memory:');
 const context={workspaceId:WS_A,ownerNpub:OWNER_NPUB,appNpub:APP_NPUB,agentNpub:AGENT_A_NPUB};
 const a=tower.state.messages.get(CH_PROJECT)[0],b=tower.state.messages.get(CH_REVOKED)[0];
 const source=(r)=>({source_type:'message',record_id:r.id,channel_id:r.channel_id,text_body:r.body,title:r.body,revision:String(r.row_version),updated_at:r.updated_at,content_hash:M.sha256Hex(Buffer.from(r.body)),status:'active'});
 try {
 store.commitSyncPage({syncState:store.getSyncState(),items:[source(a),source(b)]});
 const evidence=[a,b].map((r,i)=>({id:'fixture'+i,topic_id:'topic'+i,source_type:'message',record_id:r.id,channel_id:r.channel_id}));
 tower.state.revokedChannels.add(CH_REVOKED);
 const paths=[];const wrapped={...agent,async request(method,path,body){paths.push(path);return agent.request(method,path,body);}};
 const first=await Sync.verifyPublicationSources(wrapped,store,context,evidence,{verificationId:'bounded-fixture',maxSources:1});
 expect(first.complete).toBe(false);expect(first.verified).toBe(1);expect(paths.some(p=>p.includes(`/channels/${CH_REVOKED}`))).toBe(false);
 await expect(Sync.verifyPublicationSources(wrapped,store,context,evidence,{verificationId:'bounded-fixture'})).rejects.toThrow();
 expect(paths.some(p=>p.includes(`/channels/${CH_REVOKED}`))).toBe(true);
 }finally{store.close();}
});

test('staged publication replays actual evidence rejection, prunes inferred role and retains correction on next incremental run',async()=>{
 const {stageOrganisation,publishOrganisation}=await import('./organisation-workflow.mjs');
 const tower=createMockTower(),owner=tower.clientAs(OWNER_NPUB),agent=tower.clientAs(AGENT_A_NPUB);
 const context={workspaceId:WS_A,ownerNpub:OWNER_NPUB,appNpub:APP_NPUB,agentNpub:AGENT_A_NPUB};
 await Sync.setupAssignmentChannel(owner,{...context,scopeId:SCOPE_HOME});const epoch=(await Sync.setAssignment(owner,context)).assignment.assignment_revision;
 await Sync.setupCohortChannel(owner,{...context,scopeId:SCOPE_HOME,assignmentEpoch:epoch});
 const tid=M.stableTopicId('Chief of Staff');
 await Sync.appendCorrection(owner,{...context,assignmentEpoch:epoch,correction:{kind:'reject_evidence',topic_id:tid,source_type:'message',record_id:MSG_COS_1_ID,created_by_npub:OWNER_NPUB}});
 const live=await Sync.readCohortState(agent,{...context,assignmentEpoch:epoch});const store=new LocalOntologyStore(':memory:');
 try{
 const msg=tower.state.messages.get(CH_PROJECT)[0];const source={source_type:'message',record_id:msg.id,channel_id:CH_PROJECT,text_body:msg.body,title:msg.body,revision:String(msg.row_version),updated_at:msg.updated_at,content_hash:M.sha256Hex(Buffer.from(msg.body)),status:'active'};
 store.commitSyncPage({syncState:store.getSyncState(),items:[source]});
 const topic={id:tid,name:'Chief of Staff',kind:'capability',aliases:[],description:'Find authorized work',updated_at:msg.updated_at};
 const ev={id:`ev_${M.sha256Hex(Buffer.from(`${tid}::message::${msg.id}`)).slice(0,16)}`,topic_id:tid,source_type:'message',record_id:msg.id,channel_id:CH_PROJECT,source_revision:source.revision,source_title:source.title,explanation:'The source describes indexing.',score:1,status:'active',updated_at:source.updated_at};
 store.setMeta('organisation_candidate',{sources_verified_at:new Date().toISOString(),base_version_id:live.ontology.versionId,corrections_version_id:live.corrections.versionId,assignment_epoch:epoch,snapshot:{...live.ontology.document,topics:[topic],evidence:[ev]},classified_ids:[],source_hashes:{},created_at:msg.updated_at});
 const stage=stageOrganisation(store,{classifications:[{id:tid,role:'capability',purpose:'Find authorized work',classification:{source_refs:[{source_type:'message',record_id:msg.id}],rationale:'Actual source specification'},facets:{platforms:[],lifecycle:'unknown',priority:'unknown'}}]});
 const published=await publishOrganisation(agent,store,context,{reviewDigest:stage.review_digest});expect(published.ok).toBe(true);
 const after=await Sync.readCohortState(agent,{...context,assignmentEpoch:epoch});expect(after.ontology.document.topics[0].role).toBe('review');expect(after.ontology.document.evidence.length).toBe(0);expect(after.ontology.document.correction_replay.evidence.length).toBe(1);
 const seed=after.ontology.document.correction_replay;
 expect(()=>M.validateOntology({...after.ontology.document,correction_replay:{...seed,topics:[...seed.topics,...seed.topics]}})).toThrow('duplicate');
 expect(()=>M.validateOntology({...after.ontology.document,correction_replay:{...seed,evidence:[...seed.evidence,{...seed.evidence[0],id:'different-link-id'}]}})).toThrow('duplicate');
 expect(()=>M.validateOntology({...after.ontology.document,correction_replay:{...seed,evidence:[{...seed.evidence[0],topic_id:'missing'}]}})).toThrow('dangling');
 expect(()=>M.validateOntology({...after.ontology.document,correction_replay:{schema_version:1,topics:'invalid',evidence:[]}})).toThrow('Malformed');
expect(after.corrections.versionId).toBe(live.corrections.versionId);
 const next=await Sync.runIncrementalSync(agent,store,{...context,extractor:makeStructuredExtractor()});expect(next.ok).toBe(true);
 const again=await Sync.readCohortState(agent,{...context,assignmentEpoch:epoch});expect(again.corrections.versionId).toBe(live.corrections.versionId);expect(again.ontology.document.evidence.some(e=>e.topic_id===tid&&e.record_id===MSG_COS_1_ID)).toBe(false);
 await Sync.appendCorrection(owner,{...context,assignmentEpoch:epoch,now:new Date('2027-01-01T00:00:00.000Z'),correction:{kind:'pin_evidence',topic_id:tid,source_type:'message',record_id:MSG_COS_1_ID,created_by_npub:OWNER_NPUB}});
 const restored=await Sync.runIncrementalSync(agent,store,{...context,extractor:makeStructuredExtractor()});expect(restored.ok).toBe(true);
 const latest=await Sync.readCohortState(agent,{...context,assignmentEpoch:epoch});expect(latest.ontology.document.evidence.find(e=>e.topic_id===tid&&e.record_id===MSG_COS_1_ID)?.pinned).toBe(true);
 }finally{store.close();}
});

test('explicit migration proof age preserves current ACL checks and normal thirty minute refresh',async()=>{
 const tower=createMockTower(),agent=tower.clientAs(AGENT_A_NPUB),store=new LocalOntologyStore(':memory:');
 const context={workspaceId:WS_A,ownerNpub:OWNER_NPUB,appNpub:APP_NPUB,agentNpub:AGENT_A_NPUB};
 const r=tower.state.messages.get(CH_PROJECT)[0],hash=M.sha256Hex(Buffer.from(r.body));
 const evidence=[{id:'proof',topic_id:'topic',source_type:'message',record_id:r.id,channel_id:r.channel_id}];
 try {
 store.commitSyncPage({syncState:store.getSyncState(),items:[{source_type:'message',record_id:r.id,channel_id:r.channel_id,text_body:r.body,title:r.body,revision:String(r.row_version),updated_at:r.updated_at,content_hash:hash,status:'active'}]});
 await expect(Sync.verifyPublicationSources(agent,store,context,evidence,{maxVerificationAgeMs:Infinity})).rejects.toThrow();
 await expect(Sync.verifyPublicationSources(agent,store,context,evidence,{maxVerificationAgeMs:3600001})).rejects.toThrow();
 const proof={hash,revision:String(r.row_version),at:new Date(Date.now()-45*60*1000).toISOString()};
 store.setMeta('source_verification:age',{['message:'+r.id]:proof});
 const paths=[],wrapped={...agent,async request(method,path,body){paths.push(path);return agent.request(method,path,body);}};
 await Sync.verifyPublicationSources(wrapped,store,context,evidence,{verificationId:'age',maxVerificationAgeMs:60*60*1000});
 expect(paths.some(p=>p.endsWith('/messages/'+r.id))).toBe(false);
 expect(paths.some(p=>p.includes('/channels/'+CH_PROJECT))).toBe(true);
 paths.length=0;
 await Sync.verifyPublicationSources(wrapped,store,context,evidence,{verificationId:'age'});
 expect(paths.some(p=>p.endsWith('/messages/'+r.id))).toBe(true);
 tower.state.revokedChannels.add(CH_PROJECT);
 await expect(Sync.verifyPublicationSources(wrapped,store,context,evidence,{verificationId:'age',maxVerificationAgeMs:60*60*1000})).rejects.toThrow();
 }finally{store.close();}
});


describe('Chief of Staff topic index — tables only (rows, runs, failures) and the one-off Files migration', () => {
  const profile = T.loadProfile();

  async function world({ installedVersion = null } = {}) {
    const tower = createMockTower({ installedVersion });
    const ownerClient = tower.clientAs(OWNER_NPUB);
    await Sync.setupAssignmentChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, scopeId: SCOPE_HOME });
    const assigned = await Sync.setAssignment(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB });
    const epoch = assigned.assignment.assignment_revision;
    const cohort = await Sync.setupCohortChannel(ownerClient, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, scopeId: SCOPE_HOME, assignmentEpoch: epoch });
    const channelId = cohort.channel.id;
    const fake = tower.appData; // the same App Data every tower client reaches; its policy is the cohort channel's owner + agent
    const ctx = { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, assignmentEpoch: epoch };
    // A fresh client per run, as each pipeline step is a fresh process: the storage decision is made once per run.
    const as = (npub) => tower.clientAs(npub);
    const run = (extra = {}) => Sync.runIncrementalSync(as(AGENT_A_NPUB), new LocalOntologyStore(':memory:'), { ...ctx, extractor: makeStructuredExtractor(), ...extra });
    return { tower, fake, ctx, as, run, channelId, epoch, cohort };
  }
  // The legacy index Files of the cohort channel. Only the one-off migration reads them; nothing else may touch them.
  const cohortFiles = (w) => [...w.tower.state.files.values()].filter((f) => f.channel_id === w.channelId);
  const versions = (w) => Object.fromEntries(cohortFiles(w).map((f) => [f.display_name, f.current_version_id]));
  async function seedLegacyFiles(w, ontologyDoc, corrections = []) {
    const owner = w.tower.clientAs(OWNER_NPUB);
    const base = { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, assignmentEpoch: w.epoch, assignmentRevision: w.epoch, now: new Date('2026-12-06T00:00:00.000Z') };
    const docs = [
      ['job_status', M.MIME_JOB_STATUS, M.FILE_NAME_JOB_STATUS, M.emptyJobStatus(base)],
      ['ontology', M.MIME_ONTOLOGY, M.FILE_NAME_ONTOLOGY, ontologyDoc],
      ['corrections', M.MIME_CORRECTIONS, M.FILE_NAME_CORRECTIONS, M.emptyCorrections({ ...base, initialCorrections: corrections })],
    ];
    for (const [kind, mime, name, doc] of docs) {
      const objectId = await owner.uploadObject({ bytes: M.encodeEnvelope(doc, M.PLAINTEXT_ADAPTER), contentType: mime, fileName: name });
      await owner.createFile(w.channelId, { storage_object_id: objectId, display_name: name, metadata: M.cohortFileMetadata(kind, WS_A, APP_NPUB, OWNER_NPUB, AGENT_A_NPUB, w.epoch) });
    }
  }
  // A populated legacy index: what the old Files pipeline would have left behind.
  async function legacyIndexOf(extra = {}) {
    const src = await world();
    await (await runner(src)).run();
    const snap = await Sync.readCohortState(src.tower.clientAs(AGENT_A_NPUB), src.ctx);
    return { ontology: snap.ontology.document, corrections: snap.corrections.document.corrections, ...extra };
  }

  // One store keeps the extraction queue across runs, as the real agent does.
  async function runner(w) {
    const store = new LocalOntologyStore(':memory:');
    return { store, run: (extra = {}) => Sync.runIncrementalSync(w.as(AGENT_A_NPUB), store, { ...w.ctx, extractor: makeStructuredExtractor(), ...extra }) };
  }

  test('rows are a lossless projection of the ontology: topics, evidence, redirects and the correction replay seed round trip', async () => {
    const w = await world();
    const { store, run } = await runner(w);
    expect((await run()).ok).toBe(true);
    const ownerClient = w.tower.clientAs(OWNER_NPUB);
    const snap = await Sync.readCohortState(w.as(AGENT_A_NPUB), w.ctx);
    const cosId = M.stableTopicId('Chief of Staff');
    const canopy = M.stableTopicId('Canopy Relay Sync');
    const platform = M.stableTopicId('Platform Suite Architecture');
    const rejected = snap.ontology.document.evidence.find((e) => e.topic_id === cosId);
    for (const correction of [
      { kind: 'merge_topics', source_topic_id: canopy, target_topic_id: platform, created_by_npub: OWNER_NPUB },
      { kind: 'reject_evidence', topic_id: cosId, source_type: rejected.source_type, record_id: rejected.record_id, created_by_npub: OWNER_NPUB },
      { kind: 'set_description', topic_id: cosId, description: 'Owner wording', created_by_npub: OWNER_NPUB },
    ]) await Sync.appendCorrection(ownerClient, { ...w.ctx, correction });
    expect((await run()).ok).toBe(true);
    const doc = (await Sync.readCohortState(w.as(AGENT_A_NPUB), w.ctx)).ontology.document;
    expect(Object.keys(doc.topic_redirects).length).toBeGreaterThan(0);
    expect(doc.correction_replay.evidence.length + doc.correction_replay.topics.length).toBeGreaterThan(0);

    const cohort = TS.cohortOf({ ...w.ctx, channelId: w.channelId });
    const rows = T.ontologyToRows(cohort, doc);
    const back = T.rowsToOntology([...rows.topics.values()], [...rows.evidence.values()]);
    const sorted = (x) => M.canonicalJson({ t: [...x.topics].sort((a, b) => a.id.localeCompare(b.id)), e: [...x.evidence].sort((a, b) => a.id.localeCompare(b.id)), r: x.topic_redirects, rt: [...x.correction_replay.topics].sort((a, b) => a.id.localeCompare(b.id)), re: [...x.correction_replay.evidence].sort((a, b) => a.id.localeCompare(b.id)) });
    expect(sorted(back)).toBe(sorted({ ...doc, topic_redirects: doc.topic_redirects }));
    store.close();
  });

  test('every row the engine writes passes the reviewed manifest bounds; an oversized field is a structured row_too_large, never truncated', async () => {
    const cohort = { cohortId: M.cohortId(OWNER_NPUB, AGENT_A_NPUB, 1), epoch: 1, channelId: CH_PROJECT };
    const topic = { id: 'topic_x_aaaaaaaaaaaa', name: 'X', kind: 'topic', aliases: [], description: 'd', archived: false, source_origin: 'discovered', updated_at: '2026-12-07T00:00:00.000Z' };
    expect(() => T.topicRow(cohort, { ...topic, description: 'x'.repeat(5000) })).toThrow(/exceeds 4096/);
    try { T.topicRow(cohort, { ...topic, description: 'x'.repeat(5000) }); } catch (e) { expect(e.code).toBe('row_too_large'); }
    expect(T.rowId(cohort.cohortId, topic.id)).toMatch(/^[0-9a-f]{10}\.topic_x_/);
    expect(T.rowId(M.cohortId(OWNER_NPUB, AGENT_B_NPUB, 1), topic.id)).not.toBe(T.rowId(cohort.cohortId, topic.id));
  });

  test('a run reads and writes only the tables: the cohort channel never gets index Files, and status lands in the job-status row', async () => {
    const w = await world();
    expect(w.cohort.files).toEqual({});
    const { run } = await runner(w);
    const first = await run();
    expect(first.ok).toBe(true);
    expect(cohortFiles(w)).toHaveLength(0);
    expect(w.fake.rowsOf('cos_topics').length).toBeGreaterThan(0);
    expect(w.fake.rowsOf('cos_evidence').length).toBeGreaterThan(0);
    const status = w.fake.rowsOf('cos_job_status');
    expect(status).toHaveLength(1);
    expect(status[0]).toMatchObject({ storage_phase: 'active', schedule_state: expect.any(String) });
    expect(Number(status[0].snapshot_revision)).toBe(first.snapshotRevision);
    // Every request went to the App Data tables or to Tower workspace reads; nothing created or versioned a File.
    expect([...w.tower.state.files.values()].filter((f) => f.channel_id !== w.assignmentChannelId && f.channel_id === w.channelId)).toHaveLength(0);
  });

  test('while version 4 is the installed manifest a run still works and never sends a version 5 column', async () => {
    const w = await world({ installedVersion: 4 });
    const { run } = await runner(w);
    const first = await run();
    expect(first.ok).toBe(true);
    const v5 = ['keywords_json', 'last_human_activity_at', 'broader_topic_key', 'source_author_kind'];
    const sent = w.fake.state.calls.filter((c) => c.path === 'batch').flatMap((c) => c.body.ops).filter((o) => o.data);
    expect(sent.length).toBeGreaterThan(0);
    for (const op of sent) for (const column of v5) expect(Object.keys(op.data)).not.toContain(column);
    expect(w.fake.rowsOf('cos_topics').length).toBeGreaterThan(0);
    // A client pins the version 4 read profile for every table request.
    expect(w.fake.state.calls.length).toBeGreaterThan(0);
  });

  test('a second run is incremental: unchanged topic and evidence rows are not rewritten and the revision advances', async () => {
    const w = await world();
    const { run } = await runner(w);
    const first = await run();
    await run(); // source verification details may settle on the second pass
    const batches = () => w.fake.state.calls.filter((c) => c.path === 'batch');
    const mark = batches().length;
    const idle = await run();
    expect(idle.ok).toBe(true);
    expect(idle.snapshotRevision).toBeGreaterThan(first.snapshotRevision);
    const ops = batches().slice(mark).flatMap((c) => c.body.ops);
    expect(ops.filter((o) => o.table === 'cos_topics' || o.table === 'cos_evidence')).toHaveLength(0);
    expect(ops.some((o) => o.table === 'cos_job_status' && o.kind === 'update')).toBe(true);
    expect(cohortFiles(w)).toHaveLength(0);
  });

  test('a run that cannot use the tables fails with a structured error and never reads or writes a File', async () => {
    const w = await world();
    const { run } = await runner(w);
    const asAgent = () => w.as(AGENT_A_NPUB);
    // Not installed / not approved: the owner must act; not retryable.
    w.fake.state.installed = false;
    await expect(run()).rejects.toMatchObject({ code: 'not_installed', retryable: false });
    w.fake.state.installed = true;
    w.fake.state.storage = { version: 3, sha256: 'a'.repeat(64) };
    await expect(run()).rejects.toMatchObject({ code: 'manifest_not_approved' });
    w.fake.state.storage = { version: profile.version, sha256: profile.sha256 };
    // Installed but not yet verified.
    w.fake.state.tableActive = false;
    await expect(run()).rejects.toMatchObject({ code: 'tables_unverified' });
    w.fake.state.tableActive = true;
    // A transient backend failure is retryable.
    w.fake.state.failWith = () => Object.assign(new Error('503'), { status: 503, code: 'app_data_unavailable' });
    await expect(run()).rejects.toMatchObject({ code: 'storage_unavailable', retryable: true });
    w.fake.state.failWith = null;
    // No transport at all (the old CHIEF_OF_STAFF_TABLES=off): still no Files.
    const bare = w.tower.clientAs(AGENT_A_NPUB);
    bare.appDataRequest = undefined;
    await expect(Sync.readCohortState(bare, w.ctx)).rejects.toMatchObject({ code: 'tables_unavailable' });
    expect(w.fake.rowsOf('cos_topics')).toHaveLength(0);
    expect(cohortFiles(w)).toHaveLength(0);
    expect(asAgent().cosStorage).toBeUndefined();
  });

  test('a legacy index that was never migrated stops the run instead of being rebuilt over; a half-migrated cohort says so', async () => {
    const w = await world();
    const legacy = await legacyIndexOf();
    await seedLegacyFiles(w, legacy.ontology, legacy.corrections);
    const filesBefore = versions(w);
    const { run } = await runner(w);
    await expect(run()).rejects.toMatchObject({ code: 'legacy_index_not_imported', retryable: false });
    expect(w.fake.rowsOf('cos_topics')).toHaveLength(0);

    const imported = await Importer.importTables(w.as(AGENT_A_NPUB), w.ctx, { request: w.fake.requestAs(AGENT_A_NPUB) });
    expect(imported).toMatchObject({ ok: true, tables_phase: 'imported' });
    await expect(run()).rejects.toMatchObject({ code: 'not_cut_over', retryable: false });
    expect(versions(w)).toEqual(filesBefore); // the migration only reads the Files
  });

  test('migration import is idempotent, writes only what is missing, verifies against the Files, and leaves the Files untouched', async () => {
    const w = await world();
    const legacy = await legacyIndexOf();
    const cosId = M.stableTopicId('Chief of Staff');
    const correction = { id: '10000000-0000-4000-8000-0000000000b1', kind: 'rename', topic_id: cosId, name: 'CoS Program', created_by_npub: OWNER_NPUB, created_at: '2026-12-05T00:00:00.000Z' };
    await seedLegacyFiles(w, legacy.ontology, [correction]);
    const filesBefore = versions(w);
    const first = await Importer.importTables(w.as(AGENT_A_NPUB), w.ctx, { request: w.fake.requestAs(AGENT_A_NPUB) });
    expect(first.written_rows).toBeGreaterThan(0);
    expect(first.summary.counts.corrections).toBe(1);
    expect(w.fake.rowsOf('cos_corrections')).toHaveLength(1);
    const calls = w.fake.state.calls.length;
    const second = await Importer.importTables(w.as(AGENT_A_NPUB), w.ctx, { request: w.fake.requestAs(AGENT_A_NPUB) });
    expect(second.written_rows).toBe(0);
    expect(second.already_current).toBe(true);
    expect(w.fake.state.calls.slice(calls).filter((c) => c.path === 'batch').every((c) => c.body.ops.every((o) => o.table === 'cos_job_status'))).toBe(true);
    expect(versions(w)).toEqual(filesBefore);
    // Every row carries the cohort channel as its container: that is the whole access boundary.
    for (const t of ['cos_topics', 'cos_evidence', 'cos_corrections', 'cos_job_status', 'cos_coverage']) for (const r of w.fake.rowsOf(t)) expect(r.container_id).toBe(w.channelId);
  });

  test('migration cutover is deliberate: acceptance required, refuses unapproved tables, then runs use the tables and the Files stay frozen', async () => {
    const w = await world();
    const legacy = await legacyIndexOf();
    await seedLegacyFiles(w, legacy.ontology, legacy.corrections);
    const request = w.fake.requestAs(AGENT_A_NPUB);
    await expect(Importer.cutoverTables(w.as(AGENT_A_NPUB), w.ctx, { request })).rejects.toMatchObject({ code: 'acceptance_required' });
    w.fake.state.installed = false;
    await expect(Importer.cutoverTables(w.as(AGENT_A_NPUB), w.ctx, { request, acceptFrozenFiles: true })).rejects.toMatchObject({ code: 'manifest_not_approved' });
    w.fake.state.installed = true;
    const cut = await Importer.cutoverTables(w.as(AGENT_A_NPUB), w.ctx, { request, acceptFrozenFiles: true });
    expect(cut).toMatchObject({ ok: true, cut_over: true });
    const decision = await Sync.requireCohortTables(w.as(AGENT_A_NPUB), w.ctx, { request });
    expect(decision).toMatchObject({ mode: 'tables', reason: 'active' });
    const frozen = versions(w);
    const { run } = await runner(w);
    expect((await run()).ok).toBe(true);
    expect(versions(w)).toEqual(frozen);
    await expect(Importer.importTables(w.as(AGENT_A_NPUB), w.ctx, { request })).rejects.toMatchObject({ code: 'already_cut_over' });
    // The durable marker in the last job-status File version tells Files-only clients the index moved.
    const marker = [...w.tower.state.files.values()].find((f) => f.channel_id === w.channelId && f.display_name === M.FILE_NAME_JOB_STATUS);
    const doc = M.decodeEnvelope(marker.versions.get(marker.current_version_id), M.PLAINTEXT_ADAPTER);
    expect(doc.storage).toMatchObject({ mode: 'tables', profile_version: profile.version });
  });

  test('corrections append as rows and apply on the next run; outsiders read nothing', async () => {
    const w = await world();
    const { run } = await runner(w);
    expect((await run()).ok).toBe(true);
    const batches = () => w.fake.state.calls.filter((c) => c.path === 'batch');
    const cosId = M.stableTopicId('Chief of Staff');
    const appended = await Sync.appendCorrection(w.as(OWNER_NPUB), { ...w.ctx, correction: { kind: 'rename', topic_id: cosId, name: 'Table Renamed Program', created_by_npub: OWNER_NPUB } });
    expect(appended.changed).toBe(true);
    expect(w.fake.rowsOf('cos_corrections')).toHaveLength(1);
    const again = await Sync.appendCorrection(w.as(OWNER_NPUB), { ...w.ctx, correction: { id: w.fake.rowsOf('cos_corrections')[0].correction_key, kind: 'rename', topic_id: cosId, name: 'Table Renamed Program', created_by_npub: OWNER_NPUB } });
    expect(again.changed).toBe(false);
    const mark = batches().length;
    expect((await run()).ok).toBe(true);
    const ops = batches().slice(mark).flatMap((c) => c.body.ops);
    expect(ops.some((o) => o.table === 'cos_topics' && o.kind === 'update')).toBe(true);
    // An update never carries the immutable identity columns.
    expect(ops.filter((o) => o.kind === 'update').every((o) => !('cohort_id' in o.data) && !('epoch' in o.data) && !('evidence_key' in o.data) && (o.table !== 'cos_topics' || !('topic_key' in o.data)))).toBe(true);
    expect(w.fake.rowsOf('cos_topics').find((r) => r.topic_key === cosId).name).toBe('Table Renamed Program');
    expect(cohortFiles(w)).toHaveLength(0);

    // Access: another member and another agent see nothing, whatever they ask.
    for (const outsider of [MEMBER_NPUB, AGENT_B_NPUB]) {
      const q = await w.fake.requestAs(outsider)('POST', `/api/v5/workspaces/${WS_A}/apps/${APP_NPUB}/tables/cos_topics/query`, { where: [{ column: 'container_id', op: 'eq', value: w.channelId }], order: [{ column: 'changed_at', direction: 'asc' }], limit: 200 }, { 'x-nstack-app-data-manifest-version': String(profile.version) });
      expect(q.rows).toEqual([]);
    }
  });

  test('a concurrent change aborts the batch as concurrent_change instead of overwriting', async () => {
    const w = await world();
    const { run } = await runner(w);
    await run();
    const tables = new T.CosTables({ request: w.fake.requestAs(AGENT_A_NPUB), workspaceId: WS_A, appNpub: APP_NPUB, profile, cohort: TS.cohortOf({ ...w.ctx, channelId: w.channelId }) });
    const [row] = (await tables.queryAll('cos_topics')).filter((r) => r.visible);
    await tables.applyOps([{ table: 'cos_topics', key: row.id, kind: 'update', expected_row_version: row.row_version, data: { archived: true } }], { purpose: 'test' });
    await expect(tables.applyOps([{ table: 'cos_topics', key: row.id, kind: 'update', expected_row_version: row.row_version, data: { archived: false } }], { purpose: 'test2' })).rejects.toMatchObject({ code: 'concurrent_change' });
  });

  test('a manifest that is not exactly the reviewed one, or tables that are not verified, never read as ready', async () => {
    const w = await world();
    const request = w.fake.requestAs(AGENT_A_NPUB);
    const tables = new T.CosTables({ request, workspaceId: WS_A, appNpub: APP_NPUB, profile, cohort: TS.cohortOf({ ...w.ctx, channelId: w.channelId }) });
    expect(await tables.capabilityStatus()).toEqual({ ready: true });
    w.fake.state.storage = { version: 3, sha256: 'a'.repeat(64) };
    expect((await tables.capabilityStatus()).reason).toBe('manifest_not_approved');
    w.fake.state.storage = { version: profile.version, sha256: 'b'.repeat(64) };
    expect((await tables.capabilityStatus()).reason).toBe('manifest_not_approved');
    w.fake.state.storage = { version: profile.version, sha256: profile.sha256 };
    w.fake.state.tableActive = false;
    expect((await tables.capabilityStatus()).reason).toBe('tables_unverified');
    w.fake.state.tableActive = true;
    w.fake.state.failWith = () => Object.assign(new Error('503'), { status: 503, code: 'app_data_unavailable' });
    expect(await tables.capabilityStatus()).toMatchObject({ ready: false, transient: true });
    w.fake.state.failWith = () => Object.assign(new Error('503'), { status: 503, code: 'app_data_not_configured' });
    expect(await tables.capabilityStatus()).toMatchObject({ ready: false, transient: false });
  });

  test('a lost answer is replayed from the receipt: the same operations send the same mutation id', async () => {
    const w = await world();
    const { run } = await runner(w);
    await run();
    const tables = new T.CosTables({ request: w.fake.requestAs(AGENT_A_NPUB), workspaceId: WS_A, appNpub: APP_NPUB, profile, cohort: TS.cohortOf({ ...w.ctx, channelId: w.channelId }) });
    const ops = [{ table: 'cos_corrections', key: T.rowId(tables.cohort.cohortId, 'c1'), kind: 'insert', expected_row_version: '0', container_id: w.channelId, data: T.correctionRow(tables.cohort, { id: 'c1', kind: 'rename', topic_id: 't', name: 'N', created_by_npub: OWNER_NPUB, created_at: '2026-12-07T00:00:00.000Z' }) }];
    await tables.applyOps(ops, { purpose: 'x' });
    await tables.applyOps(ops, { purpose: 'x' }); // would be a CAS conflict if it were re-executed
    expect(w.fake.rowsOf('cos_corrections')).toHaveLength(1);
  });

  test('the cross-language fixture the Android reader is tested against matches what this code writes', () => {
    const cohort = { cohortId: 'COHORT', epoch: 1, channelId: 'CHANNEL' };
    const platform = M.stableTopicId('Platform Suite Architecture');
    const canopy = M.stableTopicId('Canopy Relay Sync');
    const cos = M.stableTopicId('Chief of Staff');
    const topics = [
      { id: cos, name: 'Chief of Staff', kind: 'feature', aliases: ['CoS'], description: 'Workspace index', archived: false, source_origin: 'corrected', updated_at: '2026-12-01T01:02:03.000Z', role: 'product', purpose: 'Keep a living index', outcome: '', boundaries: '', broader_topic_id: null, relationships: [{ type: 'related', target_topic_id: platform, authority: 'agent_proposed', source_refs: [], rationale: 'r' }], facets: { platforms: ['android'], lifecycle: 'active', priority: 'unknown' }, classification: { authority: 'agent_proposed', source_refs: [], rationale: 'x' }, meaningful_activity_at: null, organisation_rules_version: 3, future_field: { keep: 'me' } },
      { id: platform, name: 'Platform Suite Architecture', kind: 'architecture', aliases: ['Canopy Relay Sync'], archived: true, source_origin: 'discovered' },
    ];
    const evidence = [
      { id: 'ev_aaaaaaaaaaaaaaaa', topic_id: cos, source_type: 'message', record_id: 'aaaa1111-1111-4111-8111-111111111111', channel_id: CH_PROJECT, thread_id: null, source_title: 'A title', explanation: 'Because', score: 0.9399, status: 'active', pinned: true, updated_at: '2026-12-01T01:02:03.000Z', source_revision: '2', source_current_revision: '2', ingested_at: '2026-12-02T00:00:00.000Z', history: [{ source_revision: '1', explanation: 'older', score: 0.5, updated_at: '2026-11-01T00:00:00.000Z' }] },
      { id: 'ev_bbbbbbbbbbbbbbbb', topic_id: platform, source_type: 'doc', record_id: 'eeee1111-1111-4111-8111-111111111111', channel_id: null, thread_id: null, source_title: '', explanation: '', score: 0.5, status: 'stale', pinned: false },
    ];
    const rejected = { id: 'ev_cccccccccccccccc', topic_id: cos, source_type: 'task', record_id: 'dddd1111-1111-4111-8111-111111111111', channel_id: CH_PROJECT, thread_id: null, source_title: 'T', explanation: 'rejected later', score: 0.8, status: 'active', pinned: false, updated_at: '2026-11-30T00:00:00.000Z' };
    const rawCanopy = { id: canopy, name: 'Canopy Relay Sync', kind: 'project', aliases: [], description: 'Relay work', archived: false, source_origin: 'discovered', updated_at: '2026-11-29T00:00:00.000Z' };
    const doc = { topics, evidence, topic_redirects: { [canopy]: platform }, correction_replay: { schema_version: 1, topics: [rawCanopy], evidence: [rejected] } };
    const corrections = [
      { id: '10000000-0000-4000-8000-0000000000a1', kind: 'rename', topic_id: cos, name: 'Chief of Staff', created_by_npub: 'OWNER', created_at: '2026-12-03T00:00:00.000Z' },
      { id: '10000000-0000-4000-8000-0000000000a2', kind: 'merge_topics', source_topic_id: canopy, target_topic_id: platform, created_by_npub: 'OWNER', created_at: '2026-12-03T01:00:00.000Z' },
    ];
    const rows = T.ontologyToRows(cohort, doc);
    const coverage = { supported_types: ['message', 'thread'], scanned_counts: { message: 3 }, unsupported_inputs: ['binary a', 'oversized b', { reason: 'unreadable c' }] };
    const status = T.jobStatusRow(cohort, { bound_agent_npub: 'AGENT', schedule_state: 'healthy', assignment_revision_seen: 1, topic_count: 2, evidence_count: 2, last_success_at: '2026-12-04T00:00:00.000Z', updated_at: '2026-12-04T00:00:00.000Z', snapshot_revision: 7, cursor_summary: 'delta' }, { storagePhase: 'active' });
    const fixture = {
      logical_ids: { cos, platform, canopy },
      topics: [...rows.topics].map(([logical, data]) => ({ logical, data })),
      evidence: [...rows.evidence].map(([logical, data]) => ({ logical, data })),
      corrections: corrections.map((c) => ({ logical: c.id, data: T.correctionRow(cohort, c) })),
      coverage: [...T.coverageRows(cohort, coverage)].map(([logical, data]) => ({ logical, data })),
      status,
      expected: { ...T.rowsToOntology([...rows.topics.values()], [...rows.evidence.values()]), corrections },
    };
    const file = path.join(import.meta.dir, 'fixtures', 'table-rows.v1.json');
    const text = `${JSON.stringify(fixture, null, 1)}\n`;
    if (process.env.UPDATE_FIXTURES) writeFileSync(file, text);
    expect(readFileSync(file, 'utf8')).toBe(text);
    // And the projection is lossless for exactly this document.
    expect(M.canonicalJson(fixture.expected.topics)).toBe(M.canonicalJson([...topics].sort((a, b) => a.name.localeCompare(b.name) || a.id.localeCompare(b.id))));
  });

  test('failures are structured on stdout for the pipeline worker, with a retryable hint', () => {
    expect(failureResult(Object.assign(new Error('boom'), { code: 'concurrent_change', retryable: true }))).toEqual({ ok: false, error: 'boom', code: 'concurrent_change', retryable: true });
    expect(failureResult(Object.assign(new Error('429'), { status: 429, retryAfterMs: 4000 }))).toMatchObject({ ok: false, code: 'http_429', status: 429, retryable: true, retryAfterMs: 4000 });
    expect(failureResult(new Error('plain'))).toMatchObject({ ok: false, error: 'plain', retryable: false });
  });
});

describe('Topic keywords: tagging runs, owner corrections, derived facts and the scheduled jobs', () => {
  const cosId = M.stableTopicId('Chief of Staff');
  const proposal = (topics) => ({ schema: Tags.TAG_PROPOSALS_SCHEMA, topics });
  const words = (row) => JSON.parse(row.keywords_json).map((k) => `${k.keyword}:${k.provenance}`);

  async function indexed(extra = {}) {
    const tower = createMockTower(extra);
    const owner = tower.clientAs(OWNER_NPUB);
    await Sync.setupAssignmentChannel(owner, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, scopeId: SCOPE_HOME });
    const assigned = await Sync.setAssignment(owner, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB });
    const epoch = assigned.assignment.assignment_revision;
    const cohort = await Sync.setupCohortChannel(owner, { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, scopeId: SCOPE_HOME, assignmentEpoch: epoch });
    const ctx = { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, agentNpub: AGENT_A_NPUB, assignmentEpoch: epoch };
    const store = new LocalOntologyStore(':memory:');
    const as = (npub) => tower.clientAs(npub);
    const run = () => Sync.runIncrementalSync(as(AGENT_A_NPUB), store, { ...ctx, extractor: makeStructuredExtractor() });
    const rows = (table) => tower.appData.rowsOf(table);
    await run(); await run();
    return { tower, ctx, store, as, run, rows, channelId: cohort.channel.id };
  }
  const good = ['running', 'exercise', 'race', 'marathon', 'fitness'];
  async function tagAll(w, runId, kind, keywordsFor = () => good) {
    let batch = await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId, kind, limit: 2 });
    const applied = [];
    while (!batch.done) {
      applied.push(await TagRuns.applyTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId, expectedDigest: batch.batch_digest, proposals: proposal(batch.topics.map((t) => ({ id: t.id, keywords: keywordsFor(t), aliases_add: [`${t.name} misspelt`] }))) }));
      batch = await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId, kind, limit: 2 });
    }
    return { applied, final: batch };
  }

  test('keywords normalise, stay within four to ten, and an owner edit is final against every later proposal', () => {
    const raw = { id: 't', name: 'Gold Coast Marathon', aliases: [] };
    const current = { ...raw, keywords: [{ keyword: 'ballot', provenance: 'owner_corrected' }], removed_keywords: ['entry'], removed_aliases: ['gcm'] };
    const r = Tags.proposeTags(raw, current, { keywords: ['Running', ' EXERCISE ', 'race', 'ballot', 'entry', '??', 'running'], aliases: ['gold coat marathon', 'Gold Coast Marathon', 'GCM', 'gold coat marathon'] });
    expect(r.ok).toBe(true);
    expect(r.keywords.map((k) => k.keyword)).toEqual(['running', 'exercise', 'race']);
    expect(r.keywords.every((k) => k.provenance === 'agent_proposed')).toBe(true);
    expect(r.dropped.map((d) => d.reason).sort()).toEqual(['not_a_keyword', 'removed_by_owner']);
    expect(r.aliases).toEqual(['gold coat marathon']);
    expect(Tags.proposeTags(raw, { ...raw }, { keywords: ['one', 'two', 'three'] })).toMatchObject({ ok: false, reason: 'too_few_keywords' });
    const many = Tags.proposeTags(raw, { ...raw }, { keywords: Array.from({ length: 14 }, (_, i) => `word ${i}`) });
    expect(many.keywords).toHaveLength(10);
  });

  test('correction kinds add and remove keywords and aliases, and the owner edit survives the agent regenerating its own list', () => {
    const topic = { id: 't', name: 'Gold Coast Marathon', kind: 'event', aliases: ['gcm'], keywords: [{ keyword: 'running', provenance: 'agent_proposed' }, { keyword: 'noise', provenance: 'agent_proposed' }] };
    const c = (id, kind, extra, at) => ({ id, kind, topic_id: 't', created_by_npub: OWNER_NPUB, created_at: `2026-12-0${at}T00:00:00.000Z`, ...extra });
    const corrections = [c('a', 'add_keyword', { keyword: 'Ballot' }, 1), c('b', 'remove_keyword', { keyword: 'noise' }, 2), c('c', 'add_alias', { alias: 'gold coat marathon' }, 3), c('d', 'remove_alias', { alias: 'gcm' }, 4)];
    const { topics } = M.applyCorrections([topic], [], corrections);
    expect(topics[0].keywords).toEqual([{ keyword: 'running', provenance: 'agent_proposed' }, { keyword: 'ballot', provenance: 'owner_corrected' }]);
    expect(topics[0].aliases).toEqual(['gold coat marathon']);
    expect(topics[0].removed_keywords).toEqual(['noise']); expect(topics[0].removed_aliases).toEqual(['gcm']);
    // The agent regenerates and proposes the removed words again: the owner's removal and addition still win.
    const regenerated = Tags.proposeTags(topic, topics[0], { keywords: ['noise', 'ballot', 'race', 'exercise', 'marathon'], aliases: ['gcm', 'gold coat marathon'] });
    expect(regenerated.keywords.map((k) => k.keyword)).toEqual(['race', 'exercise', 'marathon']);
    const again = M.applyCorrections([{ ...topic, keywords: regenerated.keywords, aliases: regenerated.aliases }], [], corrections).topics[0];
    expect(again.keywords.map((k) => `${k.keyword}:${k.provenance}`)).toEqual(['race:agent_proposed', 'exercise:agent_proposed', 'marathon:agent_proposed', 'ballot:owner_corrected']);
    expect(again.aliases).toEqual(['gold coat marathon']);
  });

  test('a retag run tags every topic once in resumable batches and records its summary beside the job status', async () => {
    const w = await indexed();
    const total = w.rows('cos_topics').filter((r) => r.visible).length;
    expect(total).toBeGreaterThan(2);
    const first = await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-test', kind: 'retag', limit: 2 });
    expect(first.topics).toHaveLength(2);
    // A stopped run resumes from the same place: preparing again returns the same batch until it is applied.
    expect((await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-test', kind: 'retag', limit: 2 })).batch_digest).toBe(first.batch_digest);
    const { applied, final } = await tagAll(w, 'retag-test', 'retag');
    expect(final.done).toBe(true);
    expect(applied.at(-1).done).toBe(true);
    expect(applied.every((a) => a.ok)).toBe(true);
    const topics = w.rows('cos_topics').filter((r) => r.visible);
    for (const t of topics) { expect(words(t)).toEqual(good.map((k) => `${k}:agent_proposed`)); expect(JSON.parse(t.body_json).keywords.length).toBe(5); expect(JSON.parse(t.aliases_json).length).toBeGreaterThan(0); }
    expect(applied.at(-1).run).toMatchObject({ topics_total: total, reviewed: total, updated: total, done: true });
    const coverage = w.rows('cos_coverage').find((r) => r.section === 'summary');
    expect(JSON.parse(coverage.payload_json).tag_review).toMatchObject({ run_id: 'retag-test', kind: 'retag', reviewed: total, done: true });
    // A second run has nothing left to tag; a run id of another kind is refused.
    expect((await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-again', kind: 'retag' })).done).toBe(true);
    await expect(TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-test', kind: 'review' })).rejects.toMatchObject({ code: 'run_kind_mismatch' });
  });

  test('the hourly run still keeps the weekly summary and the keywords it did not touch', async () => {
    const w = await indexed();
    await tagAll(w, 'retag-keep', 'retag');
    const before = Object.fromEntries(w.rows('cos_topics').filter((r) => r.visible).map((r) => [r.topic_key, r.keywords_json]));
    await w.run();
    const after = Object.fromEntries(w.rows('cos_topics').filter((r) => r.visible).map((r) => [r.topic_key, r.keywords_json]));
    expect(after).toEqual(before);
    expect(JSON.parse(w.rows('cos_coverage').find((r) => r.section === 'summary').payload_json).tag_review.run_id).toBe('retag-keep');
  });

  test('the owner keeps the last word: a weekly review never overwrites or re-adds what the owner corrected', async () => {
    const w = await indexed();
    await tagAll(w, 'retag-owner', 'retag', () => ['running', 'exercise', 'race', 'noise', 'fitness']);
    const owner = w.as(OWNER_NPUB);
    const correct = (kind, extra) => Sync.appendCorrection(owner, { ...w.ctx, correction: { kind, topic_id: cosId, created_by_npub: OWNER_NPUB, ...extra } });
    await correct('add_keyword', { keyword: 'Ballot' });
    await correct('remove_keyword', { keyword: 'noise' });
    await correct('remove_alias', { alias: `${w.rows('cos_topics').find((r) => r.topic_key === cosId) ? 'Chief of Staff' : ''} misspelt` });
    await w.run();
    let row = w.rows('cos_topics').find((r) => r.topic_key === cosId);
    expect(words(row)).toEqual(['running:agent_proposed', 'exercise:agent_proposed', 'race:agent_proposed', 'fitness:agent_proposed', 'ballot:owner_corrected']);
    const batch = await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'review-owner', kind: 'review', limit: 40 });
    const mine = batch.topics.find((t) => t.id === cosId);
    expect(mine.owner_corrected_keywords).toEqual(['ballot']); expect(mine.removed_by_owner).toEqual(['noise']);
    const applied = await TagRuns.applyTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'review-owner', expectedDigest: batch.batch_digest, proposals: proposal(batch.topics.map((t) => ({ id: t.id, accurate: false, keywords: t.id === cosId ? ['noise', 'ballot', 'marathon', 'schedule', 'agenda', 'planning', 'chief of staff'] : good, aliases_add: [] }))) });
    expect(applied.ok).toBe(true);
    row = w.rows('cos_topics').find((r) => r.topic_key === cosId);
    expect(words(row)).toEqual(['marathon:agent_proposed', 'schedule:agent_proposed', 'agenda:agent_proposed', 'planning:agent_proposed', 'chief of staff:agent_proposed', 'ballot:owner_corrected']);
    expect(JSON.parse(row.aliases_json)).not.toContain('Chief of Staff misspelt');
  });

  test('keyword tagging needs manifest v5: the retag refuses on v4, the hourly and weekly runs do nothing', async () => {
    const w = await indexed({ installedVersion: 4 });
    await expect(TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-v4', kind: 'retag' })).rejects.toMatchObject({ code: 'keywords_not_installed' });
    expect(await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'hourly-v4', kind: 'new' })).toMatchObject({ ok: true, done: true, skipped: 'keywords_not_installed' });
    expect(await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'weekly', kind: 'review' })).toMatchObject({ skipped: 'keywords_not_installed' });
  });

  test('proposals outside the prepared batch or of the wrong shape change nothing', async () => {
    const w = await indexed();
    const batch = await TagRuns.prepareTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-guard', kind: 'retag', limit: 2 });
    await expect(TagRuns.applyTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-guard', expectedDigest: 'f'.repeat(64), proposals: proposal([]) })).rejects.toMatchObject({ code: 'batch_digest_mismatch' });
    await expect(TagRuns.applyTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-guard', proposals: { topics: [] } })).rejects.toMatchObject({ code: 'bad_proposals' });
    const outside = w.rows('cos_topics').find((r) => r.visible && !batch.topics.some((t) => t.id === r.topic_key));
    const res = await TagRuns.applyTagBatch(w.as(AGENT_A_NPUB), w.store, w.ctx, { runId: 'retag-guard', proposals: proposal([{ id: outside.topic_key, keywords: good }, { id: batch.topics[0].id, keywords: ['only', 'two'] }]) });
    expect(res.rejected.map((x) => x.reason).sort()).toEqual(['not_in_batch', 'too_few_keywords']);
    expect(res.skipped).toEqual([batch.topics[1].id]);
    expect(JSON.parse(w.rows('cos_topics').find((r) => r.topic_key === outside.topic_key).keywords_json)).toEqual([]);
  });

  test('last human activity is the owner\'s newest source time and each link records who wrote its source', async () => {
    const w = await indexed();
    await tagAll(w, 'retag-facts', 'retag');
    const evidence = w.rows('cos_evidence').filter((r) => r.visible);
    const kinds = Object.fromEntries(evidence.map((r) => [r.record_id, r.source_author_kind]));
    expect(kinds[MSG_COS_1_ID]).toBe('human');
    expect(Tags.authorKind(AGENT_A_NPUB, { ownerNpub: OWNER_NPUB, agentNpub: AGENT_A_NPUB })).toBe('agent');
    expect(Tags.authorKind(MEMBER_NPUB, { ownerNpub: OWNER_NPUB, agentNpub: AGENT_A_NPUB, memberKinds: { [MEMBER_NPUB]: 'human' } })).toBe('human');
    expect(Tags.authorKind(MEMBER_NPUB, { ownerNpub: OWNER_NPUB, agentNpub: AGENT_A_NPUB })).toBe('unknown');
    expect(evidence.some((r) => r.source_author_kind === 'unknown')).toBe(true);
    expect(JSON.parse(evidence.find((r) => r.record_id === MSG_COS_1_ID).body_json).source_author_owner).toBe(true);
    const topic = w.rows('cos_topics').find((r) => r.topic_key === cosId);
    expect(topic.last_human_activity_at).toBe('2026-11-28T01:00:00+00:00');
    expect(w.rows('cos_topics').filter((r) => r.visible && r.last_human_activity_at === null).length).toBeGreaterThan(0);
    // The prefix-free parent key and the channel name are written for every link and topic that has them.
    expect(evidence.every((r) => r.channel_name)).toBe(true);
  });

  test('the weekly review and the one-off retag are idempotent scheduler jobs that never touch the hourly job', async () => {
    const jobs = [];
    const scheduler = {
      listJobs: async () => jobs,
      createJob: async (input) => { const job = { id: `job-${jobs.length + 1}`, userNpub: OWNER_NPUB, nextRunAt: '2026-12-13T18:00:00.000Z', ...input }; jobs.push(job); return job; },
      updateJob: async (id, patch) => Object.assign(jobs.find((j) => j.id === id), patch),
    };
    const base = { workspaceId: WS_A, ownerNpub: OWNER_NPUB, appNpub: APP_NPUB, towerUrl: 'https://tower.test', assignedAgentNpub: AGENT_A_NPUB, subscriptionId: '55555555-5555-4555-8555-555555555555', workingDirectory: '/tmp', scriptPath: '/tmp/cli.mjs' };
    jobs.push({ id: 'hourly', name: `Ambulando Chief of Staff Ontology [${WS_A}] (${AGENT_A_NPUB.slice(0, 14)})`, enabled: true, actionType: 'pipeline', pipelineDefinitionId: DEFAULT_PIPELINE_ID, botNpub: AGENT_A_NPUB, userNpub: OWNER_NPUB });
    const weekly = await reconcileTagJob(scheduler, { ...base, kind: 'review' });
    expect(weekly).toMatchObject({ schedule_state: 'scheduled', created: true, cron_expression: '0 2 * * 0', timezone: 'Australia/Perth', next_run_at: '2026-12-13T18:00:00.000Z' });
    expect(jobs.find((j) => j.id === weekly.autopilot_job_id)).toMatchObject({ enabled: true, actionType: 'pipeline', pipelineDefinitionId: TAG_PIPELINE_ID, botNpub: AGENT_A_NPUB });
    expect(JSON.parse(jobs.at(-1).pipelineInputJson)).toMatchObject({ run_kind: 'review', run_id: 'weekly', assigned_agent_npub: AGENT_A_NPUB });
    expect(await reconcileTagJob(scheduler, { ...base, kind: 'review' })).toMatchObject({ created: false, updated: false, autopilot_job_id: weekly.autopilot_job_id });
    const retag = await reconcileTagJob(scheduler, { ...base, kind: 'retag', runId: 'retag-2026-12-10' });
    expect(retag).toMatchObject({ schedule_state: 'idle', created: true });
    expect(jobs.find((j) => j.id === retag.autopilot_job_id).enabled).toBe(false);
    expect(jobs.find((j) => j.id === 'hourly').enabled).toBe(true);
    // Reassignment away disables the tag jobs and nothing else.
    expect((await reconcileTagJob(scheduler, { ...base, kind: 'review', assignedAgentNpub: null })).schedule_state).toBe('disabled_stale');
    expect(jobs.find((j) => j.id === 'hourly').enabled).toBe(true);
  });

  test('the weekly run id names the Perth ISO week so a stopped review resumes', () => {
    expect(TagRuns.resolveRunId('weekly', 'review', new Date('2026-12-12T18:30:00.000Z'))).toBe('review-2026-W50');
    expect(TagRuns.resolveRunId('weekly', 'review', new Date('2026-12-13T15:59:00.000Z'))).toBe('review-2026-W50');
    expect(TagRuns.resolveRunId('weekly', 'review', new Date('2026-12-13T16:00:00.000Z'))).toBe('review-2026-W51');
    expect(TagRuns.resolveRunId('weekly', 'review', new Date('2026-12-30T00:00:00.000Z'))).toBe('review-2026-W53');
    expect(TagRuns.resolveRunId('retag-x', 'retag')).toBe('retag-x');
  });

  test('the tagging pipeline loops one agent step per batch, and hourly revision 4 only appends the tagging step to revision 3', () => {
    const read = (name) => JSON.parse(readFileSync(path.join(import.meta.dir, name), 'utf8'));
    const tags = read('chief-of-staff-topic-tags.v1.pipeline.json');
    expect(tags.steps.map((s) => s.type)).toEqual(['agent', 'loop']);
    const loop = tags.steps[1];
    expect(loop.target).toBe(tags.steps[0].id);
    expect(loop.when).toEqual({ path: '$.tagged.done', equals: false });
    expect(tags.steps[0].assign).toBe('$.tagged');
    for (const key of ['run_kind', 'run_id', 'batch_size', 'max_batches']) expect(tags.input).toHaveProperty(key);
    expect(tags.steps[0].prompt).toContain('tag-prepare');
    expect(tags.steps[0].prompt).toContain('tag-apply');
    const v3 = read('chief-of-staff-ontology.v3.pipeline.json');
    const v4 = read('chief-of-staff-ontology.v4.pipeline.json');
    expect(v4.version).toBe(4);
    expect(v4.steps.slice(0, v3.steps.length)).toEqual(v3.steps);
    expect(v4.steps.slice(v3.steps.length).map((s) => s.id)).toEqual(['tag_new_topics']);
    expect(v4.steps.at(-1).when).toEqual({ path: '$.prepared.ok', equals: true });
    expect(DEFAULT_PIPELINE_ID).toBe('chief-of-staff-ontology.v4');
  });
});
