#!/usr/bin/env node
// Ambulando-owned fresh-install schema. Existing partial releases/mappings are
// separate contracts and are never inputs to this artifact or migration targets.
import { createHash } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { resolve } from 'node:path';
const root = fileURLToPath(new URL('../', import.meta.url));
const destination = resolve(root, 'core/src/main/resources/app-schema/ambulando-core-v1.json');
const canonical = value => Array.isArray(value) ? value.map(canonical) : value && typeof value === 'object' ? Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])])) : value;
const digest = value => createHash('sha256').update(JSON.stringify(canonical(value))).digest('hex');
const uuid = (extra = {}) => ({ type: 'uuid', ...extra });
const text = (max_len = 512, extra = {}) => ({ type: 'text', max_len, ...extra });
const integer = (extra = {}) => ({ type: 'int', ...extra });
const bigint = (extra = {}) => ({ type: 'bigint', ...extra });
const bool = (extra = {}) => ({ type: 'bool', ...extra });
const timestamp = (extra = {}) => ({ type: 'timestamptz', ...extra });
const optional = value => ({ ...value, nullable: true });
const pointer = () => optional(uuid());
const metadata = () => text(32768, { default: '{}' });
const state = values => text(32, { enum: values });
const geometry = () => ({ type: 'json', max_bytes: 2048, schema: { type: 'object', additionalProperties: false, required: ['x', 'y', 'width', 'height'], properties: { x: { type: 'number' }, y: { type: 'number' }, width: { type: 'number' }, height: { type: 'number' }, rotation: { type: 'number' }, scale: { type: 'number' } } } });
const shared = { mode: 'container', read: 'ambulando.read', insert: 'ambulando.write', update_own: 'ambulando.write', update_any: 'ambulando.manage', delete_own: 'ambulando.write', delete_any: 'ambulando.manage' };
const tables = {};
const coverage = [];
function table(name, columns, { family = name, personal = false, history = false, immutable = false, indexes = [], unique = [], foreign_keys = [], signed_envelopes = [], extensions = true } = {}) {
  tables[name] = { profile: immutable ? 'IH' : 'MR', ...(personal ? { key_scope: 'actor' } : {}), ...(history ? { revision_history: true } : {}),
    columns: { id: uuid(), ...columns, ...(extensions ? { metadata_json: metadata() } : {}) }, indexes,
    ...(unique.length ? { unique } : {}), ...(foreign_keys.length ? { foreign_keys } : {}), ...(signed_envelopes.length ? { signed_envelopes } : {}), policy: personal ? { mode: 'owner_only' } : { ...shared } };
  coverage.push({ family, table: name, access: personal ? 'actor_private' : 'explicit_resource', history: history ? 'required_backend_revision_capture' : immutable ? 'append_only_domain_record' : 'cas_head' });
}
const fk = (column, target) => ({ columns: [column], table: target, references: ['id'], on_delete: 'restrict' });
const channel = () => ({ scope_id: uuid({ immutable: true }), channel_id: uuid({ immutable: true }) });
const target = () => ({ target_type: text(64), target_id: uuid() });
const object = () => ({ storage_object_id: uuid(), content_type: text(256), sha256_hex: text(64), size_bytes: bigint() });
const richComment = () => ({ ...channel(), body: text(32768), parent_comment_id: pointer(), client_record_id: pointer(), status: state(['open', 'resolved']), anchor_version: optional(bigint()), anchor_from: optional(integer()), anchor_to: optional(integer()), anchor_quote: optional(text(4096)) });

// Scope/channel topology is app-owned data. Resource IDs and hierarchy/ACLs are
// separately checked by NStack; none of these fields grants access.
table('scopes', { name: text(512), kind: state(['business_unit','department','project','customer','dm','temporary','custom']), description: optional(text(8192)), parent_scope_id: pointer(), default_channel_id: pointer(), archived_at: optional(timestamp()) }, { family: 'scope', history: true, indexes: [['name'], ['kind']] });
table('channels', { scope_id: uuid({ immutable: true }), name: text(512), kind: state(['channel','dm','system']), description: optional(text(8192)), position: optional(integer()), archived_at: optional(timestamp()), dm_pair_key: optional(text(256)) }, { family: 'channel', history: true, indexes: [['scope_id'], ['scope_id','position'], ['dm_pair_key']] });
table('channel_participants', { channel_id: uuid({ immutable: true }), actor_id: uuid({ immutable: true }), participant_npub: text(128, { immutable: true }), joined_at: timestamp(), left_at: optional(timestamp()) }, { indexes: [['channel_id']], unique: [['channel_id','actor_id']] });
table('threads', { ...channel(), source_message_id: pointer(), parent_thread_id: pointer(), title: optional(text(512)), latest: optional(timestamp()), activity_version: bigint({ default: '0', monotonic: 'increase' }), archived_at: optional(timestamp()) }, { family: 'thread', history: true, indexes: [['channel_id'], ['source_message_id'], ['parent_thread_id']] });
table('thread_adoptions', { ...channel(), thread_id: uuid({ immutable: true }), source_thread_id: uuid({ immutable: true }), source_message_id: pointer(), through_position: optional(bigint()) }, { immutable: true, indexes: [['thread_id']] });
table('messages', { ...channel(), thread_id: uuid({ immutable: true }), thread_source_message_id: optional(uuid({ immutable: true })), body: text(16000), instruction_event_json: text(32768), client_request_id: text(240, { immutable: true }), edited_at: optional(timestamp()) }, { family: 'message', history: true, indexes: [['channel_id'], ['thread_id']], unique: [['created_by_actor_id','client_request_id']], foreign_keys: [fk('thread_id','threads')], signed_envelopes: [{ event_column: 'instruction_event_json', kind: 33358, content_column: 'body', tags: { protocol: { literal: 'flightdeck_pg_message_instruction' }, workspace_id: { context: 'workspace_id' }, app_npub: { context: 'app_npub' }, record_id: { context: 'record_id' }, channel_id: { column: 'channel_id' }, thread_id: { column: 'thread_id' } } }] });
table('message_mentions', { message_id: uuid({ immutable: true }), mentioned_actor_id: pointer(), mentioned_npub: text(128), mention_kind: state(['person','agent']), label: optional(text(256)), offset_start: optional(integer()), offset_end: optional(integer()) }, { indexes: [['message_id'], ['mentioned_npub']], foreign_keys: [fk('message_id','messages')] });
table('message_attachments', { message_id: uuid({ immutable: true }), ...object(), display_name: text(512), asset_order: integer(), width: optional(integer()), height: optional(integer()), duration_millis: optional(bigint()) }, { indexes: [['message_id']], foreign_keys: [fk('message_id','messages')] });
// Bytes remain actor-private until the actual signed attachment transaction publishes them.
table('private_message_uploads', { channel_id: uuid({ immutable: true }), client_mutation_id: uuid({ immutable: true }),
  storage_object_id: pointer(), content_type: text(256, { immutable: true }), sha256_hex: text(64, { immutable: true }),
  size_bytes: bigint({ immutable: true }), file_name: text(128, { immutable: true }) }, { personal: true });
table('message_signatures', { message_id: uuid({ immutable: true }), message_row_version: bigint(), event_id: text(64), signer_pubkey: text(64), signature_hex: text(128), event_kind: integer(), signed_at_seconds: bigint(), body_sha256: text(64), signed_workspace_id: uuid(), signed_channel_id: uuid(), signed_thread_id: pointer() }, { immutable: true, indexes: [['message_id']], unique: [['event_id']], foreign_keys: [fk('message_id','messages')], extensions: false });
table('reactions', { ...channel(), ...target(), reaction: text(64), }, { indexes: [['target_id']], unique: [['target_id','created_by_actor_id','reaction']] });

// Task/relationship identities stay distinct. Required revision capture is a
// backend rule, so direct row mutation cannot omit the canonical task snapshot.
table('tasks', { ...channel(), thread_id: pointer(), title: text(512), description: optional(text(32768)), state: state(['new','backlog','ready','in_progress','review','blocked','done','archive','archived']), priority: state(['rock','pebble','sand','low','normal','high','urgent']), assigned_to_actor_id: pointer(), client_request_id: optional(text(240, { immutable: true })), reminder_source_message_id: pointer(), reminder_source_channel_id: pointer(), reminder_source_thread_id: pointer(), reminder_source_row_version: optional(bigint()), activity_version: bigint({ default: '0', monotonic: 'increase' }) }, { family: 'task', history: true, indexes: [['channel_id'], ['state'], ['thread_id'], ['assigned_to_actor_id']] });
table('task_assignments', { ...channel(), task_id: uuid({ immutable: true }), assignee_actor_id: uuid() }, { family: 'task_assignment', indexes: [['task_id']], unique: [['task_id']], foreign_keys: [fk('task_id','tasks')] });
table('task_comments', { ...richComment(), task_id: uuid({ immutable: true }) }, { family: 'task_comment', history: true, indexes: [['task_id']], foreign_keys: [fk('task_id','tasks')] });
table('task_watchers', { task_id: uuid({ immutable: true }), watching: bool() }, { personal: true, indexes: [['task_id']], unique: [['task_id']] });
table('task_relationships', { ...channel(), relationship_type: text(64), title: optional(text(512)) }, { history: true });
table('task_relationship_members', { ...channel(), relationship_id: uuid({ immutable: true }), task_id: uuid({ immutable: true }), role: text(64), position: integer() }, { indexes: [['relationship_id'], ['task_id']], foreign_keys: [fk('relationship_id','task_relationships'),fk('task_id','tasks')] });

// Bodies/assets are real storage objects, never aggregate row JSON. Domain
// version rows and engine-owned revision history serve separate purposes.
table('docs', { ...channel(), title: text(512), summary: optional(text(8192)), ...object(), current_version_id: pointer(), activity_version: bigint({ default: '0', monotonic: 'increase' }), archived_at: optional(timestamp()) }, { family: 'doc', history: true, indexes: [['channel_id'], ['title']] });
table('doc_versions', { ...channel(), doc_id: uuid({ immutable: true }), saved_row_version: bigint(), title: text(512), ...object(), save_reason: optional(text(512)) }, { immutable: true, indexes: [['doc_id']], unique: [['doc_id','saved_row_version']], foreign_keys: [fk('doc_id','docs')] });
table('doc_recovery_versions', { doc_id: uuid({ immutable: true }), private_upload_id: uuid({ immutable: true }), base_row_version: bigint(), ...object(), edit_session_id: uuid(), recovered: bool({ default: false }) }, { personal: true, indexes: [['doc_id']] });
table('private_document_uploads', { doc_id: uuid({ immutable: true }), client_mutation_id: uuid({ immutable: true }), storage_object_id: pointer(),
  content_type: text(256, { immutable: true }), sha256_hex: text(64, { immutable: true }), size_bytes: bigint({ immutable: true }), file_name: text(128, { immutable: true }),
  content_state: text(16, { enum: ['uploading', 'ready'], initial: ['uploading'], transitions: { uploading: ['ready'], ready: ['ready'] } }) },
  { personal: true, indexes: [['doc_id']], unique: [['client_mutation_id']] });
table('doc_comments', { ...richComment(), doc_id: uuid({ immutable: true }) }, { family: 'doc_comment', history: true, indexes: [['doc_id']], foreign_keys: [fk('doc_id','docs')] });
table('files', { ...channel(), folder_id: pointer(), display_name: text(512), description: optional(text(8192)), ...object(), current_version_id: pointer(), archived_at: optional(timestamp()), activity_version: bigint({ default: '0', monotonic: 'increase' }) }, { family: 'file', history: true, indexes: [['channel_id'], ['folder_id'], ['content_type']] });
table('file_folders', { ...channel(), parent_folder_id: pointer(), title: text(512), description: optional(text(8192)), archived_at: optional(timestamp()) }, { family: 'file_folder', history: true, indexes: [['channel_id'], ['parent_folder_id']] });
table('file_comments', { ...richComment(), file_id: uuid({ immutable: true }), file_version_id: pointer() }, { history: true, indexes: [['file_id']], foreign_keys: [fk('file_id','files')] });
table('file_versions', { ...channel(), file_id: uuid({ immutable: true }), saved_row_version: bigint(), display_name: text(512), ...object() }, { immutable: true, indexes: [['file_id']], unique: [['file_id','saved_row_version']], foreign_keys: [fk('file_id','files')] });
table('file_assets', { ...channel(), file_id: uuid({ immutable: true }), file_version_id: uuid({ immutable: true }), asset_path: text(1024, { immutable: true }), ...object() }, { immutable: true, indexes: [['file_id'], ['file_version_id']], unique: [['file_version_id','asset_path']], foreign_keys: [fk('file_id','files'),fk('file_version_id','file_versions')] });
table('audio_notes', { ...channel(), thread_id: pointer(), title: optional(text(512)), ...object(), duration_millis: bigint(), transcript_state: state(['pending','processing','completed','failed']), transcript: optional(text(32768)) }, { family: 'audio_note', history: true, indexes: [['channel_id'], ['thread_id']] });
table('daily_notes', { day: text(10, { immutable: true }), title: text(512), ...object(), current_version_id: pointer() }, { family: 'daily_note', personal: true, history: true, indexes: [['day']], unique: [['day']] });
table('daily_note_versions', { note_id: uuid({ immutable: true }), saved_row_version: bigint(), ...object() }, { personal: true, immutable: true, indexes: [['note_id']], foreign_keys: [fk('note_id','daily_notes')] });
table('daily_scope_shares', { grantee_actor_id: uuid({ immutable: true }), can_read: bool(), can_write: bool(), expires_at: optional(timestamp()) }, { personal: true, indexes: [['grantee_actor_id']], unique: [['grantee_actor_id']] });

// Canvases use typed layout fields. Full Excalidraw/Tiptap and other app formats
// remain versioned File bodies, retaining their canonical files and asset IDs.
table('canvases', { scope_id: pointer(), channel_id: pointer(), title: text(512), position: integer(), visibility_mode: state(['workspace','selected']), viewport: { type: 'json', max_bytes: 1024, schema: { type: 'object', additionalProperties: false, required: ['x','y','scale'], properties: { x: { type: 'number' }, y: { type: 'number' }, scale: { type: 'number', minimum: 0.2, maximum: 3 } } } }, description: optional(text(8192)), archived_at: optional(timestamp()) }, { family: 'canvas', history: true, indexes: [['scope_id'], ['channel_id']] });
table('canvas_elements', { canvas_id: uuid({ immutable: true }), kind: text(64), title: optional(text(512)), source_type: text(64), source_record_id: pointer(), source_version_id: pointer(), geometry: geometry(), sort_order: integer() }, { history: true, indexes: [['canvas_id']], foreign_keys: [fk('canvas_id','canvases')] });
table('canvas_naplets', { canvas_id: uuid({ immutable: true }), element_id: uuid({ immutable: true }), file_id: uuid(), file_version_id: pointer(), title: text(512), mime_type: text(256) }, { indexes: [['canvas_id']], foreign_keys: [fk('canvas_id','canvases'),fk('element_id','canvas_elements')] });
table('canvas_orders', { canvas_id: uuid({ immutable: true }), element_id: uuid(), order_position: integer() }, { personal: true, indexes: [['canvas_id']], unique: [['canvas_id','element_id']] });
table('context_components', { scope_id: uuid({ immutable: true }), parent_id: pointer(), title: text(512), sort_order: integer(), description: optional(text(8192)) }, { family: 'context_component', history: true, indexes: [['scope_id'], ['parent_id']] });
table('context_references', { scope_id: uuid({ immutable: true }), component_id: uuid({ immutable: true }), target_type: state(['task','doc','file','artifact']), target_record_id: pointer(), artifact_origin: optional(text(2048)), artifact_project: optional(text(128)), artifact_name: optional(text(128)), artifact_page: optional(text(128)), version_policy: optional(text(32)), sort_order: integer() }, { family: 'context_reference', history: true, indexes: [['scope_id'], ['component_id']], foreign_keys: [fk('component_id','context_components')] });

table('autopilot_connections', { name: text(512), endpoint_url: text(2048), service_npub: text(128), fips_transport_npub: optional(text(128)), enabled: bool(), archived_at: optional(timestamp()) }, { family: 'autopilot_connection', history: true });
table('workspace_agents', { connection_id: uuid({ immutable: true }), agent_npub: text(128, { immutable: true }), display_name: text(512), avatar_url: optional(text(2048)), sort_order: integer(), is_visible: bool(), archived_at: optional(timestamp()) }, { family: 'workspace_agent', history: true, indexes: [['connection_id'], ['agent_npub']], foreign_keys: [fk('connection_id','autopilot_connections')] });
table('agent_capabilities', { agent_id: uuid({ immutable: true }), capability: text(128) }, { indexes: [['agent_id']], unique: [['agent_id','capability']], foreign_keys: [fk('agent_id','workspace_agents')] });
table('agent_activities', { ...channel(), thread_id: pointer(), activity_id: text(240, { immutable: true }), agent_npub: text(128, { immutable: true }), state: state(['queued','working','waiting','completed','failed','cancelled']), label: optional(text(512)), summary: optional(text(8192)), body: optional(text(32768)), sequence: bigint({ monotonic: 'increase' }), visibility: state(['user_visible','internal']), lease_health: state(['live','stale']), queue_position: optional(integer()), terminal_at: optional(timestamp()) }, { history: true, indexes: [['channel_id'], ['thread_id'], ['activity_id']] });
table('agent_activity_commentary', { ...channel(), activity_id: uuid({ immutable: true }), body: text(32768), sequence: bigint() }, { immutable: true, indexes: [['activity_id']], foreign_keys: [fk('activity_id','agent_activities')] });
table('agent_invocations', { ...channel(), thread_id: pointer(), agent_id: uuid({ immutable: true }), command: text(32768), state: state(['requested','queued','running','completed','failed','cancelled']), session_id: optional(text(240)), result_storage_object_id: pointer() }, { history: true, indexes: [['agent_id'], ['thread_id']] });

// Personal UI state is actor-keyed. Personal rows never copy another app's
// role/grant records; workspace/group authority remains generic core authority.
table('personal_wapps', { title: text(512), description: optional(text(8192)), launch_url: optional(text(2048)), icon_url: optional(text(2048)), scope_id: pointer(), channel_id: pointer(), sort_order: integer(), status: text(64), installation_id: pointer() }, { family: 'personal_wapp', personal: true });
table('personal_pins', { resource_type: state(['thread','task','document','channel','file']), resource_id: uuid({ immutable: true }), channel_id: pointer(), scope_id: pointer(), pinned: bool(), order_position: optional(integer()), pinned_at: optional(timestamp()) }, { family: 'personal_pin', personal: true, indexes: [['resource_id']], unique: [['resource_type','resource_id']] });
table('resource_view_states', { resource_type: state(['thread','task','document','file']), resource_id: uuid({ immutable: true }), scope_id: pointer(), channel_id: pointer(), viewed_activity_version: bigint({ monotonic: 'increase', default: '0' }) }, { family: 'resource_view_state', personal: true, indexes: [['resource_id']], unique: [['resource_type','resource_id']] });
table('scope_orders', { scope_id: uuid({ immutable: true }), order_position: integer(), collapsed: bool({ default: false }) }, { family: 'scope_order', personal: true, indexes: [['scope_id']], unique: [['scope_id']] });
table('private_preferences', { preference_key: text(128, { immutable: true }), value_text: optional(text(8192)), value_bool: optional(bool()), value_int: optional(integer()), value_uuid: pointer() }, { personal: true, indexes: [['preference_key']], unique: [['preference_key']] });
table('personal_agent_settings', { agent_id: uuid({ immutable: true }), enabled: bool(), daily_token_budget: optional(bigint()), default_channel_id: pointer(), instruction: optional(text(32768)) }, { personal: true, indexes: [['agent_id']], unique: [['agent_id']] });
table('feed_subscriptions', { source_url: text(2048), title: text(512), scope_id: pointer(), channel_id: pointer(), enabled: bool(), last_seen_at: optional(timestamp()) }, { family: 'feed_subscription', personal: true, indexes: [['source_url']] });
table('feed_item_states', { subscription_id: uuid({ immutable: true }), item_key: text(1024, { immutable: true }), read: bool(), starred: bool(), archived: bool() }, { family: 'feed_item_state', personal: true, indexes: [['subscription_id']], unique: [['subscription_id','item_key']], foreign_keys: [fk('subscription_id','feed_subscriptions')] });
table('notification_preferences', { channel_id: pointer(), client_app_id: text(128), enabled: bool(), mention_only: bool(), muted_until: optional(timestamp()) }, { personal: true, indexes: [['channel_id']] });
// App-owned inbox protocol v1. Recipient-issued grants permit only an explicitly
// enrolled producer; content is hydrated with the recipient's current source ACL.
table('notification_producer_grants', { grantee_actor_id: uuid({ immutable: true }), can_read: bool(), can_write: bool() }, { personal: true, indexes: [['grantee_actor_id']], unique: [['created_by_actor_id','grantee_actor_id']], extensions: false });
// Grant identity is global: the creator remains the grantor, not a synthetic owner.
delete tables.notification_producer_grants.key_scope;
const inboxOwner = () => ({ owner_actor_id: uuid({ immutable: true }) });
const inboxPolicy = { mode: 'owner_or_grant', owner_column: 'owner_actor_id', grants: { table: 'notification_producer_grants', grantee_column: 'grantee_actor_id', read_column: 'can_read', write_column: 'can_write' } };
function inbox(name, columns, options = {}) {
  table(name, { ...inboxOwner(), ...columns }, { ...options, extensions: false });
  tables[name].policy = structuredClone(inboxPolicy);
  coverage.at(-1).access = 'recipient_or_explicit_producer_grant';
}
inbox('notification_heads', { head_seq: bigint({ default: '0', monotonic: 'increase' }), rules_revision: bigint({ default: '1', monotonic: 'increase' }), inbox_started_at: timestamp({ immutable: true }) }, { history: true, indexes: [['owner_actor_id']], unique: [['owner_actor_id']] });
inbox('notification_items', { change_seq: bigint({ monotonic: 'increase' }), source_app_id: text(64, { immutable: true }), category: text(64), status: state(['active','resolved','withdrawn','expired','revoked']), source_table: text(64), source_id: uuid(), source_event_id: optional(text(64)), source_row_version: bigint(), source_actor_id: uuid(), target_json: text(4096), reasons_json: text(2048), occurred_at: timestamp({ immutable: true }), read: bool({ default: false }), dismissed: bool({ default: false }), archived: bool({ default: false }), read_reason: optional(text(64)) }, { history: true, indexes: [['owner_actor_id','change_seq'],['owner_actor_id','status']] });
inbox('notification_changes', { change_seq: bigint(), item_id: uuid(), change_type: state(['upsert','remove']), item_row_version: bigint(), removal_reason: optional(text(64)) }, { immutable: true, indexes: [['owner_actor_id','change_seq']], unique: [['owner_actor_id','change_seq']] });
inbox('notification_producer_receipts', { producer_actor_id: uuid(), source_event_id: text(64), source_row_version: bigint(), item_id: uuid(), change_seq: bigint() }, { immutable: true, indexes: [['owner_actor_id'],['producer_actor_id']], unique: [['owner_actor_id','producer_actor_id','source_event_id','source_row_version']] });
inbox('notification_rules', { source_app_id: text(64, { immutable: true }), category: text(64, { immutable: true }), client_app_id: text(64, { immutable: true, default: '*' }), channel: text(16, { enum: ['inbox','alert'], immutable: true }), mode: state(['on','off','default']) }, { indexes: [['owner_actor_id']], unique: [['owner_actor_id','source_app_id','category','client_app_id','channel']] });
// A status change never grants permission to rewrite another author's comment.
table('file_comment_resolutions', { comment_id: uuid({ immutable: true }), status: state(['open','resolved']) }, { history: true, indexes: [['comment_id']], unique: [['comment_id']], foreign_keys: [fk('comment_id','file_comments')], extensions: false });
tables.file_comment_resolutions.policy.update_any = 'ambulando.write';
table('doc_comment_resolutions', { comment_id: uuid({ immutable: true }), status: state(['open','resolved']) }, { history: true, indexes: [['comment_id']], unique: [['comment_id']], foreign_keys: [fk('comment_id','doc_comments')], extensions: false });
tables.doc_comment_resolutions.policy.update_any = 'ambulando.write';
delete tables.notification_rules.policy.grants.write_column;
for (const [name, column] of Object.entries({runtime_installation_id: optional(text(64)), runtime_actor_npub: optional(text(128)), runtime_service_npub: optional(text(128)), runtime_endpoint_url: optional(text(2048)), producer_resource_id: pointer(), binding_revision: optional(bigint())})) tables.workspace_agents.columns[name] = column;

// Native Reminders remain ordinary private-channel tasks. Their source-message
// references are typed columns on tasks; there is no invented reminders table.

// Personal Inbox & Chief of Staff capture preparation protocol v1.
// Stored inside each member's private Inbox channel (user holds manage; assigned CoS
// holds read+write only). User-owned disposition/selection/handoff tables enforce
// ambulando.manage on all mutations; producer tables enforce own-write / immutable IH
// and creator-bound foreign keys so contributors cannot forge human selections or
// mutate another actor's proposals.
const inboxUserManaged = {
  mode: 'container',
  read: 'ambulando.read',
  insert: 'ambulando.manage',
  update_own: 'ambulando.manage',
  update_any: 'ambulando.manage',
  delete_own: 'ambulando.manage',
  delete_any: 'ambulando.manage',
};
const inboxUserImmutable = {
  mode: 'container',
  read: 'ambulando.read',
  insert: 'ambulando.manage',
};
const inboxProducerOwn = {
  mode: 'container',
  read: 'ambulando.read',
  insert: 'ambulando.write',
  update_own: 'ambulando.write',
  delete_own: 'ambulando.write',
};
const inboxProducerImmutable = {
  mode: 'container',
  read: 'ambulando.read',
  insert: 'ambulando.write',
};
const sameCreatorFk = (column, target) => ({ columns: [column], table: target, references: ['id'], on_delete: 'restrict', same_creator: true });

table('inbox_bindings', {
  owner_actor_id: uuid({ immutable: true }),
  owner_npub: text(128, { immutable: true }),
  inbox_scope_id: pointer(),
  assigned_cos_actor_id: pointer(),
  assigned_cos_npub: optional(text(128)),
  assigned_cos_display_name: optional(text(256)),
  assignment_revision: bigint({ default: '0', monotonic: 'increase' }),
  runtime_kind: optional(state(['autopilot', 'cloud'])),
  runtime_installation_id: optional(text(128)),
  runtime_endpoint_url: optional(text(2048)),
  contract_version: integer({ default: 1 }),
  skill_version: text(64, { default: 'processing-inbox.v1' }),
  provisioning_state: state(['active', 'awaiting_scope', 'unassigned']),
}, {
  family: 'personal_inbox_binding',
  history: true,
  indexes: [['container_id'], ['owner_actor_id'], ['assigned_cos_actor_id']],
  unique: [['owner_actor_id']],
});
tables.inbox_bindings.policy = { ...inboxUserManaged };

table('capture_items', {
  source_message_id: uuid({ immutable: true }),
  source_thread_id: uuid({ immutable: true }),
  source_row_version: bigint({ default: '1', monotonic: 'increase' }),
  captured_at: timestamp({ immutable: true }),
  processing_generation: bigint({ default: '1', monotonic: 'increase' }),
  disposition: state(['active', 'processed', 'archived']),
  active_proposal_id: pointer(),
  active_selection_id: pointer(),
  active_handoff_id: pointer(),
  processed_at: optional(timestamp()),
}, {
  family: 'personal_inbox_capture',
  history: true,
  indexes: [['container_id', 'disposition', 'captured_at'], ['source_message_id'], ['source_thread_id']],
  unique: [['source_message_id']],
  foreign_keys: [sameCreatorFk('source_message_id', 'messages'), sameCreatorFk('source_thread_id', 'threads')],
});
tables.capture_items.policy = { ...inboxUserManaged };

table('capture_preparations', {
  capture_item_id: uuid({ immutable: true }),
  processing_generation: bigint({ immutable: true }),
  source_row_version: bigint(),
  assignment_revision: bigint({ immutable: true }),
  assigned_producer_actor_id: uuid({ immutable: true }),
  assigned_producer_npub: text(128, { immutable: true }),
  runtime_kind: state(['autopilot', 'cloud']),
  status: state(['claimed', 'preparing', 'ready', 'failed', 'expired', 'superseded']),
  attempt_operation_id: text(128),
  lease_expires_at: timestamp(),
  proposal_id: pointer(),
  error_code: optional(text(128)),
  error_message: optional(text(1024)),
  coverage_json: text(8192, { default: '{}' }),
}, {
  family: 'personal_inbox_preparation',
  history: true,
  indexes: [['capture_item_id', 'processing_generation'], ['status']],
  unique: [['capture_item_id', 'processing_generation', 'assignment_revision', 'assigned_producer_actor_id']],
  foreign_keys: [fk('capture_item_id', 'capture_items')],
});
tables.capture_preparations.policy = { ...inboxProducerOwn };

table('capture_proposals', {
  capture_item_id: uuid({ immutable: true }),
  processing_generation: bigint({ immutable: true }),
  source_message_id: uuid({ immutable: true }),
  source_row_version: bigint({ immutable: true }),
  assignment_revision: bigint({ immutable: true }),
  preparing_actor_npub: text(128, { immutable: true }),
  contract_version: integer({ immutable: true }),
  skill_version: text(64, { immutable: true }),
  interpretation: text(2048, { immutable: true }),
  commentary_message_id: pointer(),
  topics_evidence_json: text(8192, { default: '[]', immutable: true }),
  coverage_gaps_json: text(4096, { default: '[]', immutable: true }),
  content_sha256: text(64, { immutable: true }),
}, {
  family: 'personal_inbox_proposal',
  immutable: true,
  indexes: [['capture_item_id', 'processing_generation'], ['source_message_id']],
  foreign_keys: [fk('capture_item_id', 'capture_items'), fk('source_message_id', 'messages')],
});
tables.capture_proposals.policy = { ...inboxProducerImmutable };

table('proposal_options', {
  proposal_id: uuid({ immutable: true }),
  option_key: text(64, { immutable: true }),
  presentation_order: integer({ immutable: true }),
  is_recommendation: bool({ default: false, immutable: true }),
  is_chat_handoff: bool({ default: false, immutable: true }),
  label: text(256, { immutable: true }),
  rationale: optional(text(1024, { immutable: true })),
  action_kind: text(64, { immutable: true }),
  payload_version: integer({ default: 1, immutable: true }),
  destination_scope_id: pointer(),
  destination_channel_id: pointer(),
  destination_thread_id: pointer(),
  destination_label: text(256, { immutable: true }),
  prepared_body: text(16000, { immutable: true }),
  prepared_mentions_json: text(8192, { default: '[]', immutable: true }),
  action_payload_json: text(16384, { default: '{}', immutable: true }),
  referenced_sources_json: text(8192, { default: '[]', immutable: true }),
  preconditions_json: text(4096, { default: '{}', immutable: true }),
}, {
  family: 'personal_inbox_option',
  immutable: true,
  indexes: [['proposal_id']],
  unique: [['proposal_id', 'option_key'], ['proposal_id', 'presentation_order']],
  foreign_keys: [sameCreatorFk('proposal_id', 'capture_proposals')],
});
tables.proposal_options.policy = { ...inboxProducerImmutable };

table('capture_selections', {
  capture_item_id: uuid({ immutable: true }),
  processing_generation: bigint({ immutable: true }),
  proposal_id: pointer(),
  proposal_content_sha256: optional(text(64, { immutable: true })),
  option_id: pointer(),
  option_key: text(64, { immutable: true }),
  selection_kind: state(['proposal_option', 'chat_handoff', 'archive']),
  operation_id: text(128, { immutable: true }),
  destination_channel_id: pointer(),
  destination_thread_id: pointer(),
  destination_message_id: pointer(),
  selected_outgoing_body: optional(text(16000, { immutable: true })),
  selected_mentions_json: text(8192, { default: '[]', immutable: true }),
  signed_instruction_event_json: optional(text(32768, { immutable: true })),
  outgoing_body_sha256: optional(text(64, { immutable: true })),
  signed_event_id: optional(text(64, { immutable: true })),
  selected_at: timestamp({ immutable: true }),
}, {
  family: 'personal_inbox_selection',
  immutable: true,
  indexes: [['capture_item_id'], ['proposal_id']],
  unique: [['capture_item_id', 'processing_generation'], ['operation_id']],
  foreign_keys: [sameCreatorFk('capture_item_id', 'capture_items'), fk('proposal_id', 'capture_proposals'), fk('option_id', 'proposal_options')],
});
tables.capture_selections.policy = { ...inboxUserImmutable };

table('capture_handoffs', {
  capture_item_id: uuid({ immutable: true }),
  selection_id: uuid({ immutable: true }),
  operation_id: text(128, { immutable: true }),
  action_kind: text(64, { immutable: true }),
  status: state(['pending', 'uncertain', 'confirmed', 'failed']),
  destination_scope_id: pointer(),
  destination_channel_id: pointer(),
  destination_thread_id: pointer(),
  destination_message_id: pointer(),
  destination_record_type: optional(text(64)),
  destination_record_id: pointer(),
  destination_label: text(256),
  signed_event_id: optional(text(64)),
  error_code: optional(text(128)),
  error_message: optional(text(1024)),
  completed_at: optional(timestamp()),
}, {
  family: 'personal_inbox_handoff',
  history: true,
  indexes: [['capture_item_id'], ['status']],
  unique: [['selection_id'], ['operation_id']],
  foreign_keys: [sameCreatorFk('capture_item_id', 'capture_items'), sameCreatorFk('selection_id', 'capture_selections')],
});
tables.capture_handoffs.policy = { ...inboxUserManaged };

// Committed commentary has its own contiguous sequence domain. Lifecycle updates
// never stand in for a commentary cursor or reserve an uncommitted sequence.
tables.agent_activities.columns.commentary_head_seq = bigint({ default: '0', monotonic: 'increase' });
tables.agent_activity_commentary.indexes = [['activity_id','sequence']];
tables.agent_activity_commentary.unique = [['activity_id','sequence']];

// Native object opens identify the canonical binding by object UUID. These
// indexes keep receipt recovery and second-device reads targeted and bounded.
tables.private_message_uploads.indexes.push(['storage_object_id']);
tables.message_attachments.indexes.push(['storage_object_id']);

// Authored message helper rows may reference only their own author's source.
// Generic creator-bound FKs enforce this even when a caller bypasses this app.
for (const name of ['message_mentions','message_attachments','message_signatures']) {
  for (const relation of tables[name].foreign_keys) if (relation.table === 'messages') relation.same_creator = true;
}

// Authorship is enforced by server policy even for a direct generic writer.
// Collaborative source heads retain contributor edits; signed messages always
// require the original author's proof. Management does not bypass signatures.
for (const name of ['tasks','task_relationships','task_relationship_members','docs','files','file_folders','canvas_elements','canvas_naplets','context_components','context_references']) {
  tables[name].policy.update_any = 'ambulando.write';
}
// Topology, configuration and producer outputs are controlled by the actual
// resource manager, not by self-declared roles in metadata.
for (const name of ['scopes','channels','channel_participants','autopilot_connections','workspace_agents','agent_capabilities','agent_activities','agent_activity_commentary']) {
  tables[name].policy.insert = 'ambulando.manage';
  tables[name].policy.update_own = 'ambulando.manage';
  tables[name].policy.delete_own = 'ambulando.manage';
}
// A signed revision cannot be written by another author, including a manager.
delete tables.messages.policy.update_any;

// Fresh resources are the authoritative containment graph. The app projects the
// current scope/channel IDs locally instead of freezing duplicate authority in
// every descendant body. Personal links remain ordinary app-owned references.
for (const [name, definition] of Object.entries(tables)) {
  if (definition.policy.mode !== 'container') continue;
  const removed = new Set(['scope_id', 'channel_id'].filter(key => key in definition.columns));
  for (const key of removed) delete definition.columns[key];
  const projectIndex = index => [...new Set(index.map(key => removed.has(key) ? 'container_id' : key))];
  definition.indexes = [...new Map(definition.indexes.map(projectIndex).map(index => [JSON.stringify(index), index])).values()];
  if (definition.unique) definition.unique = definition.unique.map(projectIndex);
  if (definition.signed_envelopes) for (const proof of definition.signed_envelopes) {
    if (proof.tags.channel_id?.column === 'channel_id') proof.tags.channel_id = { context: 'resource_id' };
  }
  if (name === 'scopes' || name === 'channels') definition.resource_key = true;
}
delete tables.scopes.columns.parent_scope_id;
// A pending upload is a real app-owned head, not a fabricated completed version.
// Only its immutable content pointer is absent; hash/length describe actual local bytes.
for (const name of ['docs', 'files']) {
  tables[name].columns.storage_object_id.nullable = true;
  tables[name].columns.content_state = text(16, { enum: ['uploading', 'ready'], initial: ['uploading'], transitions: { uploading: ['ready'], ready: ['ready'] } });
}
// DocumentSaver's editor protocol needs server-fenced sessions at every head mutation, independently of row history.
tables.docs.edit_session_required = true;
// Private/internal execution state remains in Autopilot; this shared app table
// carries only material explicitly intended for the authorized user's surface.
tables.agent_activities.columns.visibility.enum = ['user_visible'];

const manifest = { version: 1, app_slug: 'ambulando', verbs: { 'ambulando.read': 'resource.read', 'ambulando.write': 'resource.write', 'ambulando.manage': 'resource.manage' }, tables };

// Installation profiles. NStack never reuses an installed version, so the same
// reviewed content is offered at the next version above each frozen released
// base. Fresh workspaces install version 1. Clients accept only these exact
// version/digest pairs; any other installed state fails closed.
const releasedBases = await Promise.all(['ambulando-core-v1-60-tables.json'].map(async name => {
  const frozen = JSON.parse(await readFile(resolve(root, 'tools/app-schema-baselines', name), 'utf8'));
  if (digest(frozen.manifest) !== frozen.manifest_sha256) throw new Error(`Released base ${name} digest differs`);
  if (frozen.manifest.app_slug !== manifest.app_slug || digest(frozen.manifest.verbs) !== digest(manifest.verbs)) throw new Error(`Released base ${name} is not an ancestor`);
  // Upgrades currently only add tables; a released table never changes shape.
  for (const [table, definition] of Object.entries(frozen.manifest.tables)) if (!tables[table] || digest(definition) !== digest(tables[table])) throw new Error(`Released table ${table} changed`);
  return frozen.manifest;
}));
const profileAt = version => ({ ...manifest, version });
const profiles = new Map([[1, { manifest_version: 1, manifest_sha256: digest(profileAt(1)), install_from: [{ manifest_version: 0, manifest_sha256: null }] }]]);
for (const base of releasedBases) {
  const version = base.version + 1;
  const profile = profiles.get(version) ?? { manifest_version: version, manifest_sha256: digest(profileAt(version)), install_from: [] };
  profile.install_from.push({ manifest_version: base.version, manifest_sha256: digest(base) });
  profiles.set(version, profile);
}
const installationProfiles = [...profiles.values()].sort((a, b) => a.manifest_version - b.manifest_version);
const sourcePaths = [
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/transport/Records.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/transport/WorkRecords.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/surfaces/SurfaceRecords.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/transport/WorkAPI.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/surfaces/SurfacesAPI.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/transport/DocumentVersions.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/transport/TextFilesAPI.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/transport/Reminders.kt',
  'core/src/main/kotlin/studio/otherstuff/ambulando/core/goals/GoalsAPI.kt',
];
const artifact = {
  contract: 'org.ambulando.schema.v1', deployment_mode: 'fresh_app', app_slug: 'ambulando', app_npub: 'npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5', manifest_sha256: digest(manifest), manifest,
  installation_profiles: installationProfiles,
  required_capabilities: ['workspaces.core.v1','app-data.v5','app-installation.v1','app-resources.v1','app-edit-sessions.v1','app-owner-storage.v1','app-object-publication.v1','app-member-resource-create.v1','app-resource-manage-policy.v1','app-creator-bound-references.v1'],
  required_contracts: ['workspace-authority.v1','app-installation.v1','app-resources.v1','app-resource-hierarchy.v1','app-row-history.v1','app-resource-storage.v1','app-signed-envelopes.v1','app-edit-sessions.v1','app-owner-storage.v1','app-object-publication.v1','app-member-resource-create.v1','app-resource-manage-policy.v1','app-creator-bound-references.v1'].map(id => ({ id, version: 1 })),
  readiness: { status: 'native_candidate', client_routing_enabled: true, existing_installations: 'unchanged', inherited_legacy_grants: false },
  domain_coverage: coverage,
  authority_boundary: { core_owned: ['actors','workspace_memberships','groups','resource_hierarchy','resource_grants','row_revision_history','object_access_bindings'],
    app_relationship_fields: 'Generic resource IDs and parent graph determine current scope/channel containment. The app projects these IDs for local UI rows; private personal references remain app data. No duplicate body field grants authority.',
    metadata_json: 'Only bounded unknown extensions; known domain facts remain normalized columns and child records. Not a canonical row aggregate.' },
  blocked_workflows: [
    { id: 'manager_activation', reason: 'Source routing is enabled for the manager-authorized candidate. Publication and shared service activation require manager acceptance of source, device, producer and upgrade evidence.' },
    { id: 'connected_agent_runtime', reason: 'Agent execution needs an actually configured Autopilot installation, current owning-manager channel binding, explicit source access and separately approved recipient notification grant. Schema rows alone prove no execution or delivery.' },
    { id: 'push_delivery', reason: 'Push needs a real configured provider project and credentials; inbox updates are not evidence of push delivery.' },
    { id: 'daily_note_delegation', reason: 'Personal share records alone do not authorize another actor. Delegation requires an independently verified generic grant contract.' },
    { id: 'managed_napplet_runtime', reason: 'Managed collections and release activation require an actual connected runtime and their separate app contract. File-backed private apps retain canonical Files, versions and assets.' },
  ],
  separate_app_contracts: ['Goals: existing Goal.VERSION1/MIME/metadata in canonical versioned Files; explicit fresh profile, existing relational installations unchanged','Briefing reader/producer protocol','Napplet runtime collections'],
  sources: await Promise.all(sourcePaths.map(async path => ({ path, sha256: createHash('sha256').update(await readFile(resolve(root, path))).digest('hex') }))),
  generator: 'tools/build-core-app-schema.mjs',
};
const modulePath = process.env.NSTACK_MANIFEST_VALIDATOR;
if (modulePath) {
  const validator = await import(pathToFileURL(resolve(modulePath)).href);
  validator.validateManifest(manifest);
  if (validator.digest(manifest) !== artifact.manifest_sha256) throw new Error('Backend and app schema digests differ');
  for (const base of releasedBases) {
    const next = profileAt(base.version + 1);
    validator.validateManifest(next); validator.additive(base, next);
    if (validator.digest(base) !== digest(base) || validator.digest(next) !== digest(next)) throw new Error('Backend and app profile digests differ');
  }
}
const bytes = JSON.stringify(artifact, null, 2) + '\n';
if (process.argv.includes('--check')) {
  if (await readFile(destination, 'utf8') !== bytes) throw new Error('Fresh schema artifact differs; regenerate tools/build-core-app-schema.mjs');
} else await writeFile(destination, bytes);
console.log(JSON.stringify({ contract: artifact.contract, deployment_mode: artifact.deployment_mode, table_count: Object.keys(tables).length, manifest_sha256: artifact.manifest_sha256, installation_profiles: installationProfiles, ready_for_client_activation: artifact.readiness.client_routing_enabled }));
