import {test,expect} from 'bun:test';
import * as O from './organisation.mjs';
import * as M from './model.mjs';
import {mergeStructuredExtraction} from './extractor.mjs';
import {LocalOntologyStore} from './store.mjs';
import {stageOrganisation,publishOrganisation} from './organisation-workflow.mjs';
const at='2020-01-01T00:00:00.000Z',later='2026-11-29T00:00:00.000Z';
const ref={source_type:'message',record_id:'10000000-0000-4000-8000-000000000001',channel_id:'20000000-0000-4000-8000-000000000001'};
const topic=(id='subject')=>({id,name:id,kind:'topic',aliases:[],description:'',archived:false,updated_at:at});
const evidence=(id='subject')=>({id:'ev_'+id,topic_id:id,...ref,source_title:'Actual source',source_revision:'1',explanation:'Grounded source description',score:1,status:'active',pinned:false,updated_at:at});
const proposal=(role='capability')=>({role,purpose:'Read and discuss workspace documents',outcome:role==='initiative'?'Migrate preserved documents into the approved new editor':'',classification:{authority:'human_confirmed',source_refs:[ref],rationale:'Actual specification'},broader_topic_id:null,relationships:[],facets:{platforms:[],lifecycle:'unknown',priority:'unknown'}});

test('lasting aim and activity have distinct role/prominence; agent cannot mint human authority',()=>{
 const aim=O.organiseTopic(proposal('lasting_aim'),topic('aim'),[evidence('aim')]);
 const fix=O.organiseTopic({...proposal('activity'),broader_topic_id:'subject',broader_provenance:proposal().classification},topic('fix'),[evidence('fix')]);
 expect(aim.role).toBe('lasting_aim');expect(fix.role).toBe('activity');expect(aim.classification.authority).toBe('agent_proposed');
 expect(()=>O.validateOrganisation([{...aim,broader_topic_id:'subject'},topic()],[evidence('aim')])).toThrow();
});
test('finite initiative needs its own outcome; capability needs independent purpose',()=>{
 expect(()=>O.organiseTopic({...proposal('initiative'),outcome:''},topic(),[evidence()])).toThrow('outcome');
 expect(()=>O.organiseTopic({...proposal(),purpose:''},topic(),[evidence()])).toThrow('purpose');
 expect(O.organiseTopic(proposal('initiative'),topic(),[evidence()]).outcome).toContain('Migrate');
});
test('unknown parent, cycles and related links cannot become browsing homes',()=>{
 const a=O.organiseTopic(proposal(),topic('a'),[evidence('a')]);
 expect(()=>O.validateOrganisation([{...a,broader_topic_id:'missing',broader_provenance:a.classification}],[evidence('a')])).toThrow('Dangling');
 expect(()=>O.validateOrganisation([{...a,broader_topic_id:'b',broader_provenance:a.classification},{...a,id:'b',broader_topic_id:'a',broader_provenance:a.classification}],[evidence('a'),evidence('b')])).toThrow('cycle');
 expect(()=>O.validateOrganisation([{...a,relationships:[{type:'related',target_topic_id:'missing'}]}],[evidence('a')])).toThrow();
});
test('provenance must be nonempty and bound to the specific topic, including home',()=>{
 expect(()=>O.organiseTopic({...proposal(),classification:{source_refs:[]}},topic(),[evidence()])).toThrow();
 const t=O.organiseTopic(proposal(),topic(),[evidence()]);
 expect(()=>O.validateOrganisation([t,topic('different')],[evidence('different')])).toThrow('provenance');
 expect(()=>O.validateOrganisation([{...t,broader_topic_id:'parent'},topic('parent')],[evidence()])).toThrow('provenance');
});
test('archival, priority and meaningful recency are never inferred from old date or refresh',()=>{
 const t=O.organiseTopic({...proposal(),meaningful_activity_at:later},topic(),[evidence()]);
 expect(t.archived).toBe(false);expect(t.meaningful_activity_at).toBeNull();expect(t.facets.lifecycle).toBe('unknown');expect(t.facets.priority).toBe('unknown');
 expect(()=>O.organiseTopic({...proposal(),facets:{lifecycle:'completed'}},topic(),[evidence()])).toThrow('source refs');
 const event={type:'incident',source_ref:ref,rationale:'Source reports this concrete incident'};
 expect(()=>O.organiseTopic({...proposal(),meaningful_event:event},topic(),[evidence()],{sources:[{...ref,updated_at:later}]})).toThrow('event time');
 const verified=O.organiseTopic({...proposal(),meaningful_event:event},topic(),[evidence()],{sources:[{...ref,source_event_at:at,updated_at:later}]});
 expect(verified.meaningful_activity_at).toBe(at);expect(verified.meaningful_event.type).toBe('incident');
});
test('more than 200 topics and all evidence survive a bounded refresh, aliases reuse stable identity',()=>{
 const topics=Array.from({length:225},(_,i)=>topic('topic'+i));const ev=topics.map(t=>evidence(t.id));
 const active=[{...ref,text_body:'One source',title:'Actual source',revision:'1',updated_at:at,content_hash:'h'}];
 const merged=mergeStructuredExtraction({topics:[]},active,{topics,evidence:ev},{batchSources:active});
 expect(merged.topics.length).toBe(225);expect(merged.evidence.length).toBe(225);
 const old={...topic(),aliases:['Android source variant']};
 const variant=mergeStructuredExtraction({topics:[{name:'Android source variant',kind:'capability',evidence:[{...ref,explanation:'Same concept on this platform',score:1}]}]},active,{topics:[old],evidence:[evidence()]},{batchSources:active});
 expect(variant.topics.length).toBe(1);expect(variant.topics[0].id).toBe('subject');
});
test('correction and merged identity survive full classification and next incremental pass',()=>{
 const corrections=[{id:'c1',kind:'rename',topic_id:'subject',name:'Preferred human label',created_at:at},{id:'c2',kind:'set_kind',topic_id:'subject',topic_kind:'capability',created_at:at}];
 const classified=O.organiseTopic(proposal('activity'),topic(),[evidence()]);
 const rebuilt=M.applyCorrections([classified],[evidence()],corrections);
 const active=[{...ref,text_body:'Actual source',title:'Actual source',revision:'1',updated_at:at}];
 const next=mergeStructuredExtraction({topics:[]},active,rebuilt,{batchSources:[]});
 const reapplied=M.applyCorrections(next.topics,next.evidence,corrections);
 expect(reapplied.topics[0].name).toBe('Preferred human label');expect(reapplied.topics[0].role).toBe('capability');expect(reapplied.topics[0].classification.authority).toBe('human_confirmed');
 const merged=M.applyCorrections([topic('a'),topic('b'),{...topic('c'),broader_topic_id:'a'}],[evidence('a'),evidence('b')],[{id:'m',kind:'merge_topics',source_topic_id:'a',target_topic_id:'b',created_at:at}]);
 expect(merged.topics.find(t=>t.id==='c').broader_topic_id).toBe('b');expect(merged.mergeRedirects.get('a')).toBe('b');
});
test('SQLite preserves hierarchy, provenance and evidence times without changing cursor',()=>{
 const store=new LocalOntologyStore(':memory:');try {
 const parent=O.organiseTopic(proposal(),topic('parent'),[evidence('parent')]);
 const child=O.organiseTopic({...proposal('activity'),broader_topic_id:'parent',broader_provenance:proposal().classification},topic('child'),[evidence('child')]);
 store.setMeta('cursor-proof','unchanged');store.replaceIndex([parent,child],[{...evidence('child'),source_event_at:at,source_edited_at:later}]);
 const found=store.lookup('child')[0];expect(found.role).toBe('activity');expect(found.broader_path[0].id).toBe('parent');expect(found.evidence[0].source_event_at).toBe(at);expect(found.meaningful_activity_at).toBeNull();expect(store.getMeta('cursor-proof')).toBe('unchanged');
 }finally{store.close();}
});
test('candidate rejects synthetic correction, unknown topic and unreviewed publication before any API write',async()=>{
 const store=new LocalOntologyStore(':memory:');try {
 store.setMeta('organisation_candidate',{sources_verified_at:new Date().toISOString(),snapshot:{topics:[topic()],evidence:[evidence()]},classified_ids:[],source_hashes:{}});
 expect(()=>stageOrganisation(store,{classifications:[{id:'missing',...proposal()}]})).toThrow('Unknown');
 expect(()=>stageOrganisation(store,{classifications:[],corrections:[{kind:'rename'}]})).toThrow('cannot create');
 let calls=0;const client={request(){calls++;throw Error('unexpected');}};
 await expect(publishOrganisation(client,store,{},{})).rejects.toThrow('digest');expect(calls).toBe(0);
 }finally{store.close();}
});

test('revoked classification support returns surviving concept to review and removes stale relationship/facet claims',()=>{
 const old=O.organiseTopic({...proposal(),broader_topic_id:'parent',broader_provenance:proposal().classification},topic(),[evidence()]);
 const revoked=O.pruneUnsupportedOrganisation([old],[])[0];
 expect(revoked.role).toBe('review');expect(revoked.broader_topic_id).toBeNull();expect(revoked.organisation_rules_version).toBeUndefined();expect(revoked.facets.lifecycle).toBe('unknown');
});
test('default browsing shows subjects; small fixes stay available through hierarchy and search',()=>{
 const store=new LocalOntologyStore(':memory:');try {
 const parent=O.organiseTopic(proposal(),topic('parent'),[evidence('parent')]);
 const child=O.organiseTopic({...proposal('activity'),broader_topic_id:'parent',broader_provenance:proposal().classification},topic('small fix'),[evidence('small fix')]);
 store.replaceIndex([parent,child],[evidence('parent'),evidence('small fix')]);
 expect(store.lookup('').map(t=>t.id)).toEqual(['parent']);expect(store.lookup('small fix')[0].broader_path[0].id).toBe('parent');expect(store.lookup('parent')[0].children[0].id).toBe('small fix');
 }finally{store.close();}
});

test('compact extraction context includes all 255 names; larger catalogs disclose a source-relevant rotating shortlist',async()=>{
 const {buildExtractionBatch}=await import('./extractor.mjs');
 const topics=Array.from({length:255},(_,i)=>({...topic('concept'+i),role:'review'}));
 const source={...ref,title:'Specific concern',text_body:'A short specification',revision:'1',content_hash:'h',updated_at:at};
 const full=buildExtractionBatch([source],{topics});
 expect(full.existing_topics.length).toBe(255);expect(full.catalog_coverage.complete).toBe(true);expect(Buffer.byteLength(JSON.stringify(full))).toBeLessThanOrEqual(120000);
 const huge=Array.from({length:1000},(_,i)=>({...topic('concept'+i),aliases:i===999?['needle-subject']:[]}));
 const bounded=buildExtractionBatch([{...source,title:'needle-subject'}],{topics:huge},[],{maxBatchBytes:20000});
 expect(bounded.catalog_coverage.complete).toBe(false);expect(bounded.catalog_coverage.total).toBe(1000);expect(bounded.existing_topics.some(t=>t.id==='concept999')).toBe(true);expect(Buffer.byteLength(JSON.stringify(bounded))).toBeLessThanOrEqual(20000);
});

test('resuming a staged subject pass is idempotent and preserves original evidence identity',()=>{
 const store=new LocalOntologyStore(':memory:');try{
 store.commitSyncPage({syncState:store.getSyncState(),items:[{...ref,title:'Application specification',text_body:'An independently useful application',revision:'1',content_hash:'h',updated_at:at,status:'active'}]});
 store.setMeta('organisation_candidate',{sources_verified_at:later,created_at:at,snapshot:{topics:[topic()],evidence:[evidence()]},classified_ids:[],source_hashes:{}});
 const subject={name:'Independent application',role:'product',purpose:'Read and discuss authorized work',source_refs:[ref],classification:{source_refs:[ref],rationale:'Actual application specification'},facets:{platforms:[],lifecycle:'unknown',priority:'unknown'}};
 const one=stageOrganisation(store,{subjects:[subject],classifications:[]});const two=stageOrganisation(store,{subjects:[subject],classifications:[]});
 expect(two.review_digest).toBe(one.review_digest);const c=store.getMeta('organisation_candidate');expect(c.snapshot.topics.length).toBe(2);expect(c.snapshot.evidence.length).toBe(2);expect(c.snapshot.evidence.some(e=>e.id==='ev_subject')).toBe(true);
 }finally{store.close();}
});

test('reject replay prunes unsupported inferred assertions after corrections and preserves independently supported home',()=>{
 const ref2={...ref,record_id:'10000000-0000-4000-8000-000000000002'};
 const ev1=evidence(),ev2={...evidence(),id:'ev2',...ref2};
 const t=O.organiseTopic({...proposal(),broader_topic_id:'parent',broader_provenance:{source_refs:[ref2],rationale:'Independent home source'},relationships:[{type:'related',target_topic_id:'parent',source_refs:[ref],rationale:'Rejected link support'}]},topic(),[ev1,ev2]);
 const correction={id:'reject',kind:'reject_evidence',topic_id:t.id,...ref,created_at:at};
 const pruned=M.applyCorrections([t,topic('parent')],[ev1,ev2],[correction]);
 expect(pruned.topics[1]?.role ?? pruned.topics[0].role).toBeDefined();const child=pruned.topics.find(x=>x.id===t.id);
 expect(child.role).toBe('review');expect(child.broader_topic_id).toBe('parent');expect(child.relationships.length).toBe(0);expect(pruned.evidence.length).toBe(1);expect(()=>O.validateOrganisation(pruned.topics,pruned.evidence)).not.toThrow();
 const next=mergeStructuredExtraction({topics:[]},[{...ref2,title:'Still authorized',text_body:'Independent evidence',updated_at:later,revision:'1'}],pruned,{batchSources:[]});
 expect(M.applyCorrections(next.topics,next.evidence,[correction]).topics.find(x=>x.id===t.id).role).toBe('review');
});
test('only an actual replayed set_kind supports a human-confirmed role after its inferred evidence is rejected',()=>{
 const t=O.organiseTopic(proposal(),topic(),[evidence()]);
 const reject={id:'reject',kind:'reject_evidence',topic_id:t.id,...ref,created_at:later};
 const setKind={id:'kind-proof',kind:'set_kind',topic_id:t.id,topic_kind:'capability',created_at:at};
 const actual=M.applyCorrections([t],[evidence()],[setKind,reject]);
 expect(actual.topics[0].role).toBe('capability');expect(actual.topics[0].classification.correction_id).toBe('kind-proof');expect(actual.topics[0].classification.source_refs).toEqual([]);expect(()=>O.validateOrganisation(actual.topics,actual.evidence)).not.toThrow();
 const forged={...t,classification:{authority:'human_confirmed',correction_id:'kind-proof',source_refs:[],rationale:'Forged claim'}};
 const fake=M.applyCorrections([forged],[],[]);expect(fake.topics[0].role).toBe('review');expect(fake.topics[0].classification.authority).toBe('agent_proposed');
});

test('sparse replay retains only correction-affected records and raw source identity wins the overlay',()=>{
 const rawTopics=Array.from({length:255},(_,i)=>({...topic('t'+i),source_origin:'discovered',broader_topic_id:null,relationships:[],description:'x'.repeat(500)}));const rawEvidence=rawTopics.map(t=>({...evidence(t.id),id:`ev_${M.sha256Hex(Buffer.from(`${t.id}::${ref.source_type}::${ref.record_id}`)).slice(0,16)}`}));
 const applied=M.applyCorrections(rawTopics,rawEvidence,[{id:'rename',kind:'rename',topic_id:'t7',name:'Preferred name',created_at:later}]);
 const seed=M.buildCorrectionReplay(rawTopics,rawEvidence,applied.topics,applied.evidence);
 expect(seed.topics.length).toBe(1);expect(seed.topics[0].id).toBe('t7');expect(Buffer.byteLength(JSON.stringify(seed))).toBeLessThan(2000);
 const restored=M.correctionReplaySeed({...applied,correction_replay:seed});expect(restored.topics.find(t=>t.id==='t7').name).toBe('t7');
 const explicit={...rawEvidence[0],score:0.4};const overlay=M.correctionReplaySeed({topics:rawTopics,evidence:[{...explicit,score:0.99,id:'changed-id'}],correction_replay:{schema_version:1,topics:[],evidence:[explicit]}});
 expect(overlay.evidence.length).toBe(1);expect(overlay.evidence[0].score).toBe(0.4);
 const future={topics:rawTopics,evidence:rawEvidence,correction_replay:{schema_version:2,future:true}};
 expect(M.correctionReplaySeed(future).topics).toBe(rawTopics);expect(()=>M.correctionReplaySeed(future,{strict:true})).toThrow('Unsupported');
});
test('ontology envelope accepts exactly 4MiB and rejects one extra byte without truncating evidence',()=>{
 const overhead=M.encodeEnvelope({padding:''}).byteLength;
 const exact={padding:'x'.repeat(M.MAX_BYTES-overhead)};expect(M.encodeEnvelope(exact).byteLength).toBe(M.MAX_BYTES);expect(M.decodeEnvelope(M.encodeEnvelope(exact)).padding.length).toBe(exact.padding.length);
 expect(()=>M.encodeEnvelope({padding:exact.padding+'x'})).toThrow('4 MiB');
});
