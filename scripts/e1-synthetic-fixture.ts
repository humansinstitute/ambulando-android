// Run with Bun against the prewrapped web pilot checkout. Generates only disposable synthetic material.
import { resolve } from 'node:path';
import { writeFile } from 'node:fs/promises';

const [source, output] = process.argv.slice(2);
if (!source || !output) throw new Error('Supply web checkout and new private fixture path');
const sdk = resolve(source, 'src/e1/vendor');
const { E1WorkspaceKeyring } = await import(resolve(sdk, 'workspace-e1-keyring.ts'));
const { deriveE1InviteKey, signE1Event, e1InviteRedemptionPayload, e1InviteAcceptancePayload } =
  await import(resolve(sdk, 'workspace-e1.ts'));
const { getPublicKey, finalizeEvent, nip44 } = await import(Bun.resolveSync('nostr-tools', sdk));
const ring = new E1WorkspaceKeyring();
ring.unlock();
const issuerSecretKey = new Uint8Array(32).fill(1);
const actor = new Uint8Array(32).fill(2);
const pubkeyHex = getPublicKey(issuerSecretKey);
const recipient = getPublicKey(actor);
const args = {
  workspace_uuid: '11111111-1111-4111-8111-111111111111',
  issuerSecretKey,
  capability_set_digest: 'aebb83eb17cbd53c3ee5382d88c9de301c47cde5eca708d03b1f91e13647f9e3',
};
const first = await ring.initializeEncryptedWorkspace(args);
const second = await ring.manualRotateEpoch({ ...args, recipientPubkeys: [], currentMemberPubkeys: [pubkeyHex], membershipRevision: 1 });
const identity = {
  pubkeyHex,
  nip44Decrypt: async (p, s) => nip44.decrypt(s, nip44.getConversationKey(issuerSecretKey, p)),
  signEvent: async t => finalizeEvent(t, issuerSecretKey),
  nip44Encrypt: async (p, s) => nip44.encrypt(s, nip44.getConversationKey(issuerSecretKey, p)),
};
const inv = await ring.preparePrewrappedInvite({
  workspace_uuid: args.workspace_uuid, inviterIdentity: identity, historyGrantMode: 'all_retained', ttlSeconds: 3600,
});
const now = inv.anchorEvent.created_at;
const proof = signE1Event('nstack-invite-redemption-v1', e1InviteRedemptionPayload(inv.anchorEvent.id, recipient),
  await deriveE1InviteKey(inv.inviteSecret, 'redeem'), now);
const acceptance = signE1Event('nstack-invite-acceptance-v1',
  e1InviteAcceptancePayload(args.workspace_uuid, inv.anchorEvent.id, proof.id), actor, now);
ring.rememberPrewrappedInviteHolder({
  workspaceId: args.workspace_uuid, inviterPubkey: pubkeyHex, anchorEvent: inv.anchorEvent, acceptanceEvent: acceptance, codeProof: proof,
});
const third = await ring.manualRotateEpoch({
  ...args, recipientPubkeys: [recipient], currentMemberPubkeys: [pubkeyHex, recipient], membershipRevision: 2,
});
await writeFile(output, JSON.stringify({
  anchor_event: inv.anchorEvent, grant_events: inv.grantEvents,
  epochs: [first.epochEvent, second.epochEvent], policy_event: second.policyEvent,
  synthetic: Array.from(inv.inviteSecret), roll: third,
}), { mode: 0o600, flag: 'wx' });
