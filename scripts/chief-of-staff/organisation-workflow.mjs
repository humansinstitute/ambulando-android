import * as M from './model.mjs';
import * as O from './organisation.mjs';
import * as Sync from './sync.mjs';

const digest = value => M.sha256Hex(Buffer.from(M.canonicalJson(value)));
export const candidateDigest = c => digest({base:c.base_version_id,corrections:c.corrections_version_id,snapshot:c.snapshot,hashes:c.source_hashes});
const sourceKey = s => `${s.source_type}:${s.record_id}`;
/** Resumable candidate; never modifies the live index or source/extraction cursors. */
export async function prepareOrganisation(client, store, context, { limit = 25 } = {}) {
  const check = await Sync.assertActiveAssignment(client, context);
  if (!check.ok) throw new Error('Stale assignment');
  const assignmentEpoch = check.assignment.assignment_revision;
  const live = await Sync.readCohortState(client, { ...context, assignmentEpoch });
  if (live.state !== 'ready') throw new Error('Private cohort unavailable');
  let candidate = store.getMeta('organisation_candidate');
  if (candidate && (candidate.base_version_id !== live.ontology.versionId || candidate.corrections_version_id !== live.corrections.versionId || candidate.assignment_epoch !== assignmentEpoch)) throw new Error('Concurrent ontology/correction/assignment change: candidate retained; review and explicitly abandon before restaging');
  if (!candidate) {
    candidate = { base_version_id:live.ontology.versionId, corrections_version_id:live.corrections.versionId, assignment_epoch:assignmentEpoch,
      original:live.ontology.document, snapshot:structuredClone(live.ontology.document), classified_ids:[], source_hashes:{}, created_at:new Date().toISOString() };
    candidate.snapshot.topics = candidate.snapshot.topics.map(O.organisationDefaults);
    store.setMeta('organisation_candidate', candidate);
  }
  const verified=await Sync.verifyPublicationSources(client,store,context,M.correctionReplaySeed(candidate.snapshot,{strict:true}).evidence,{refreshChanged:true,verificationId:`prepare:${candidate.base_version_id}`,maxSources:40});
  if(!verified.complete)return {ok:false,verification_pending:true,...verified};
  candidate.sources_verified_at=new Date().toISOString();candidate.history_verification_pending=false;
  if(!candidate.review_digest)for(const e of candidate.snapshot.evidence){const source=store.getSource(e.source_type,e.record_id);if(source)candidate.source_hashes[sourceKey(source)]=source.content_hash;}
  store.setMeta('organisation_candidate',candidate);
  const pending = candidate.snapshot.topics.filter(t=>!candidate.classified_ids.includes(t.id));
  const topics = pending.slice(0, Math.max(1, Math.min(100, limit))).map(t=>{
    const evidence = candidate.snapshot.evidence.filter(e=>e.topic_id === t.id);
    const sources = evidence.map(e=>{
      const s=store.getSource(e.source_type,e.record_id);
      if (!s || s.status !== 'active') return { ...e, excerpt:null, unavailable:true };
      candidate.source_hashes[sourceKey(s)] = s.content_hash;
      return { ...e, excerpt:s.text_body.slice(0,2400), classification_source_revision:s.revision, source_edited_at:s.source_edited_at ?? null, ingested_at:s.first_ingested_at ?? null, source_event_at:s.source_event_at ?? null };
    });
    return { ...t, evidence:sources };
  });
  store.setMeta('organisation_candidate', candidate);
  return { ok:true, base_version_id:candidate.base_version_id, assignment_epoch:assignmentEpoch, rules_version:O.RULES_VERSION, rules:O.RULES,
    catalog:candidate.snapshot.topics.map(t=>({id:t.id,name:t.name,role:t.role,purpose:t.purpose,broader_topic_id:t.broader_topic_id})), topics, remaining:pending.length,
    instructions:'Classify each topic from actual source excerpts, never historical placement proposals or labels alone. Return {classifications:[{id,role,purpose,outcome,boundaries,broader_topic_id,broader_provenance,classification:{authority:agent_proposed,source_refs:[{source_type,record_id}],rationale},relationships:[],facets:{platforms:[],lifecycle:unknown,priority:unknown},facet_provenance:{}}]}. Missing/ambiguous evidence stays review. No synthetic corrections. Preserve names, IDs, evidence and archive flags. Lasting aims stay separate roots. Do not infer recency from edited times.' };
}
export function stageOrganisation(store, proposals) {
  const candidate = store.getMeta('organisation_candidate');
  if (!candidate) throw new Error('Prepare organisation first');
  if(candidate.history_verification_pending || !candidate.sources_verified_at)throw new Error('Current candidate source verification incomplete');
  if (!Array.isArray(proposals.classifications) || proposals.classifications.length > 100) throw new Error('Invalid bounded classification batch');
  const byId=new Map(candidate.snapshot.topics.map(t=>[t.id,t]));
  const activeSources=store.listActiveSources();
  for (const subject of proposals.subjects || []) {
    const id=M.stableTopicId(subject.name);
    const sourceEvidence=(subject.source_refs || []).map(ref=>candidate.snapshot.evidence.find(e=>sourceKey(e)===sourceKey(ref)));
    if(!sourceEvidence.length || sourceEvidence.some(e=>!e))throw new Error('New subject requires existing evidence');
    for(const e of sourceEvidence) {const k=`${id}::${e.source_type}::${e.record_id}`;const evidenceId=`ev_${M.sha256Hex(Buffer.from(k)).slice(0,16)}`;if(!candidate.snapshot.evidence.some(existing=>existing.id===evidenceId))candidate.snapshot.evidence.push({...e,id:evidenceId,topic_id:id});}
    const t=O.organiseTopic(subject,byId.get(id) || {id,name:subject.name,kind:subject.role,aliases:subject.aliases || [],description:subject.purpose || '',source_origin:'discovered',archived:false,updated_at:candidate.created_at},candidate.snapshot.evidence,{sources:activeSources});
    byId.set(id,t);if(!candidate.classified_ids.includes(id))candidate.classified_ids.push(id);
  }
  for (const raw of proposals.classifications) {
    const t=byId.get(raw.id); if (!t) throw new Error('Unknown classification topic');
    for(const ref of raw.classification?.source_refs || []) {
      const source=store.getSource(ref.source_type,ref.record_id);
      if(!source || source.status!=='active')throw new Error('Classification source unavailable');
      if(candidate.source_hashes[sourceKey(source)] && candidate.source_hashes[sourceKey(source)]!==source.content_hash)throw new Error('Classification source changed');
      candidate.source_hashes[sourceKey(source)]=source.content_hash;
    }
    byId.set(t.id,O.organiseTopic(raw,t,candidate.snapshot.evidence,{sources:activeSources}));
    if (!candidate.classified_ids.includes(t.id)) candidate.classified_ids.push(t.id);
  }
  candidate.snapshot.topics=[...byId.values()];
  O.validateOrganisation(candidate.snapshot.topics,candidate.snapshot.evidence);
  // Human corrections come only from the independently versioned authoritative File at publication.
  if (proposals.corrections?.length) throw new Error('Classification cannot create corrections');
  candidate.review_digest=candidateDigest(candidate);
  store.setMeta('organisation_candidate',candidate);
  return {ok:true,review_digest:candidate.review_digest,remaining:candidate.snapshot.topics.length-candidate.classified_ids.length,...O.treatmentSummary(candidate.snapshot.topics)};
}
export async function publishOrganisation(client,store,context,{reviewDigest,now=new Date(),maxVerificationAgeMs=30*60*1000}={}) {
  const c=store.getMeta('organisation_candidate');
  if (!c || !reviewDigest || c.review_digest !== reviewDigest) throw new Error('Exact reviewed candidate digest required');
  if(candidateDigest(c)!==reviewDigest)throw new Error('Candidate content changed after review');
  if (c.classified_ids.length !== c.snapshot.topics.length) throw new Error('Full existing-set classification incomplete');
  const guard=await Sync.assertActiveAssignment(client,context);
  if (!guard.ok || guard.assignment.assignment_revision !== c.assignment_epoch) throw new Error('Stale assignment');
  const live=await Sync.readCohortState(client,{...context,assignmentEpoch:c.assignment_epoch});
  if (live.ontology.versionId !== c.base_version_id || live.corrections.versionId !== c.corrections_version_id) throw new Error('Concurrent ontology/correction change');
  for (const [k,h] of Object.entries(c.source_hashes)) {
    const [type,id]=k.split(':');const s=store.getSource(type,id);
    if (!s || s.status !== 'active' || s.content_hash !== h) throw new Error('Candidate source changed/revoked');
  }
  // Revalidate all evidence against current source ACLs/revisions. No unverified local authority.
  const verified=await Sync.verifyPublicationSources(client,store,context,M.correctionReplaySeed(c.snapshot,{strict:true}).evidence,{verificationId:`prepare:${c.base_version_id}`,maxSources:Infinity,maxVerificationAgeMs});
  if(!verified.complete)return {ok:false,verification_pending:true,...verified};
  const applied=M.applyCorrections(c.snapshot.topics,c.snapshot.evidence,live.corrections.document.corrections);
  const snapshot=M.validateOntology({...c.snapshot, topics:applied.topics, evidence:applied.evidence,
    correction_replay:M.buildCorrectionReplay(M.correctionReplaySeed(c.snapshot,{strict:true}).topics,M.correctionReplaySeed(c.snapshot,{strict:true}).evidence,applied.topics,applied.evidence),
    organisation_rules_version:O.RULES_VERSION, organisation_review_digest:reviewDigest,
    snapshot_revision:live.ontology.document.snapshot_revision+1, generated_at:now.toISOString()});
  const finalCheck=await Sync.assertActiveAssignment(client,context);
  const corrections=await Sync.readCohortState(client,{...context,assignmentEpoch:c.assignment_epoch});
  if (!finalCheck.ok || finalCheck.assignment.assignment_revision !== c.assignment_epoch || corrections.corrections.versionId !== c.corrections_version_id || corrections.ontology.versionId !== c.base_version_id) throw new Error('Concurrent assignment/correction/ontology change before publication');
  const saved=await Sync.writeVerifiedVersion(client,live.cohort.files.ontology.id,c.base_version_id,M.encodeEnvelope(snapshot),M.MIME_ONTOLOGY,M.FILE_NAME_ONTOLOGY);
  store.replaceIndex(snapshot.topics,snapshot.evidence);
  store.setMeta('organisation_last_published',{...c,published_version_id:saved.versionId,published_at:now.toISOString()});
  store.setMeta('organisation_candidate',null);
  return {ok:true,version_id:saved.versionId,review_digest:reviewDigest,corrections_count:live.corrections.document.corrections.length,...O.treatmentSummary(snapshot.topics),evidence_count:snapshot.evidence.length};
}

/** Explicit recovery into a staged candidate only; immutable historical Files remain untouched. */
export async function recoverOrganisationHistory(client,store,context) {
  const c=store.getMeta('organisation_candidate');if(!c) throw new Error('Prepare candidate before recovery');
  const live=await Sync.readCohortState(client,{...context,assignmentEpoch:c.assignment_epoch});
  if(live.ontology.versionId!==c.base_version_id)throw new Error('Concurrent ontology change');
  const root=`/api/v4/flightdeck-pg/workspaces/${context.workspaceId}`;
  const versions=await Sync.listAll(client,`${root}/files/${live.cohort.files.ontology.id}/versions`,'versions');
  const byId=new Map(c.snapshot.topics.map(t=>[t.id,t])), byEv=new Map(c.snapshot.evidence.map(e=>[e.id,e]));
  c.recovered_versions=[];
  for(const v of versions.sort((a,b)=>b.version_number-a.version_number)) {
    const bytes=await client.readVersionBytes(live.cohort.files.ontology.id,v.id,{maxBytes:M.MAX_BYTES});
    if(M.sha256Hex(bytes)!==v.sha256_hex)throw new Error('Historical snapshot digest mismatch');
    const old=M.validateOntology(M.decodeEnvelope(bytes),context);
    if(old.assignment_revision_seen!==c.assignment_epoch)continue;
    for(const t of old.topics)if(!byId.has(t.id))byId.set(t.id,O.organisationDefaults(t));
    for(const e of old.evidence)if(!byEv.has(e.id))byEv.set(e.id,e);
    c.recovered_versions.push({id:v.id,sha256_hex:v.sha256_hex});
  }
  const recovered=M.applyCorrections([...byId.values()],[...byEv.values()],live.corrections.document.corrections);
  // Store only the private staging candidate; prepare exports no excerpts until current verification completes.
  c.history_verification_pending=true;
  c.snapshot.topics=recovered.topics;c.snapshot.evidence=recovered.evidence;
  c.review_digest=null;store.setMeta('organisation_candidate',c);
  return {ok:true,history_versions:c.recovered_versions.length,topics:c.snapshot.topics.length,evidence:c.snapshot.evidence.length};
}

/** Human-stated aim comes from a current dual-authorized owner message, never a fabricated Goal. */
export async function preserveOwnerAim(client,store,context,{recordId,name}) {
  const c=store.getMeta('organisation_candidate');if(!c)throw new Error('Prepare candidate first');
  const fetched=await Sync.fetchVerifiedSource(client,store,{...context,sourceType:'message',recordId});
  const r=fetched.record;
  const compact=x=>String(x).toLowerCase().replace(/[^a-z0-9]/g,'');
  if(!fetched.available || r.created_by_actor_npub!==context.ownerNpub || !compact(r.body).includes(compact(name)))throw new Error('Aim is not an explicit verified owner statement');
  const source={source_type:'message',record_id:r.id,channel_id:r.channel_id,thread_id:r.thread_id,title:r.body.slice(0,80),text_body:r.body,revision:String(r.row_version),updated_at:r.updated_at,source_event_at:r.created_at,source_author_npub:r.created_by_actor_npub,content_hash:M.sha256Hex(Buffer.from(r.body)),status:'active'};
  store.commitSyncPage({syncState:store.getSyncState(),items:[source]});
  const id=M.stableTopicId(name);const ref={source_type:'message',record_id:r.id,channel_id:r.channel_id,source_revision:String(r.row_version)};
  const e={id:`ev_${M.sha256Hex(Buffer.from(`${id}::message::${r.id}`)).slice(0,16)}`,topic_id:id,...ref,thread_id:r.thread_id,source_title:r.body.slice(0,80),explanation:'Pete explicitly contrasts quick small changes with his ongoing desire to make agent-human interaction less stressful.',score:1,status:'active',pinned:false,updated_at:r.updated_at,source_event_at:r.created_at,source_edited_at:r.updated_at,ingested_at:new Date().toISOString()};
  if(!c.snapshot.evidence.some(x=>x.id===e.id))c.snapshot.evidence.push(e);
  const t=O.organiseTopic({role:'lasting_aim',purpose:name,classification:{authority:'human_stated',source_refs:[ref],rationale:'Explicit ongoing desire stated by the workspace owner in this message.'},relationships:[],facets:{platforms:[],lifecycle:'unknown',priority:'unknown'}}, {id,name,kind:'lasting_aim',aliases:[],description:name,source_origin:'discovered',archived:false,updated_at:r.updated_at}, c.snapshot.evidence,{human:true,sources:[source]});
  if(!c.snapshot.topics.some(x=>x.id===id))c.snapshot.topics.push(t);
  if(!c.classified_ids.includes(id))c.classified_ids.push(id);
  c.source_hashes[sourceKey(source)]=source.content_hash;c.review_digest=null;store.setMeta('organisation_candidate',c);
  return {ok:true,topic_id:id,source_ref:ref,authority:'human_stated'};
}
