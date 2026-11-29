/** Application-owned, additive organisation contract. Never derives authority from a label. */
export const RULES_VERSION = 3;
export const ROLES = new Set(['lasting_aim', 'product', 'capability', 'initiative', 'activity', 'reference', 'review']);
export const AUTHORITIES = new Set(['human_stated', 'human_confirmed', 'agent_proposed']);
export const RULES = [
  'Identify role before prominence: lasting_aim, product, capability, initiative, activity, reference, or review.',
  'Lasting aims describe continuing desired progress, capabilities enduring useful purpose, initiatives their own finite outcome, activities specific changes/incidents/decisions/deliveries, references context.',
  'Require independently useful purpose or outcome for promotion; frequency and releases never establish it.',
  'Preserve stable identities, preferred names, definitions, boundaries, aliases, evidence and durable corrections; merge only demonstrated equivalents.',
  'Use broader_topic_id only for a browsing home, related and contributes_to relationships separately. Contributions never prove success.',
  'Keep product, role, platform, lifecycle and priority independent; no equal-depth requirement.',
  'Keep minor activities searchable beneath their subject; quiet explicit concerns stay visible.',
  'Cite source refs and authority for every classification, home, relationship and facet. Agent suggestions remain agent_proposed.',
  'Separate meaningful source event time, ingestion time and source edit time; refresh/edit timestamps never establish meaningful activity.',
  'Importance follows explicit priorities, consequences or goal connections, never volume; query relevance is independent.',
  'Lifecycle/archival needs explicit evidence, never age, names or stale deadlines.',
  'Automated connections are proposals for review, never automatic shared navigation changes, source moves, task routing or dispatch.',
];
export const roleForKind = (kind) => ({ goal:'lasting_aim', lasting_aim:'lasting_aim', product:'product', capability:'capability', initiative:'initiative', activity:'activity', reference:'reference', review:'review' })[String(kind).toLowerCase().replaceAll(' ', '_')] || 'review';
export function organisationDefaults(t) {
  return { role: 'review', broader_topic_id: null, relationships: [], facets: { platforms: [], lifecycle: 'unknown', priority: 'unknown' }, classification: { authority: 'agent_proposed', source_refs: [], rationale: 'Legacy topic awaiting evidence review.' }, meaningful_activity_at: null, ...t };
}
const key = (r) => `${r.source_type}:${r.record_id}`;
/** Each proposal's provenance is restricted to its actually authorized topic evidence. */
export function organiseTopic(raw, topic, evidence, { human = false, sources = [] } = {}) {
  const allowed = new Map(evidence.filter(e => e.topic_id === topic.id).map(e => [key(e), e]));
  const refs = (items) => {
    if (!Array.isArray(items) || !items.length) throw new Error(`Missing organisation source refs: ${topic.id}`);
    return items.map(r => {
      const e = allowed.get(key(r));
      if (!e || (r.channel_id && r.channel_id !== e.channel_id)) throw new Error(`Unbound organisation source ref: ${topic.id}`);
      return { source_type:e.source_type, record_id:e.record_id, channel_id:e.channel_id ?? null, source_revision:sources.find(s=>key(s)===key(e))?.revision ?? e.source_current_revision ?? e.source_revision ?? null };
    });
  };
  const provenance = (p) => ({ authority: human && AUTHORITIES.has(p?.authority) ? p.authority : 'agent_proposed', source_refs: refs(p?.source_refs), rationale: String(p?.rationale || '').slice(0, 1000) });
  if (!ROLES.has(raw.role)) throw new Error(`Invalid topic role: ${raw.role}`);
  const classification = provenance(raw.classification);
  if (['capability','initiative','product','lasting_aim'].includes(raw.role) && !String(raw.purpose || '').trim()) throw new Error(`Prominent subject requires purpose/outcome: ${topic.id}`);
  if (raw.role === 'initiative' && !String(raw.outcome || '').trim()) throw new Error(`Finite initiative requires own outcome: ${topic.id}`);
  const facets = { platforms: [], lifecycle: 'unknown', priority: 'unknown', ...(raw.facets || {}) };
  if (!Array.isArray(facets.platforms) || facets.platforms.some(x => typeof x !== 'string')) throw new Error('Invalid platform facet');
  if (!['unknown','active','paused','completed','archived'].includes(facets.lifecycle) || !['unknown','low','normal','high','urgent'].includes(facets.priority)) throw new Error('Invalid lifecycle/priority facet');
  const facet_provenance = {};
  for (const f of ['platforms','lifecycle','priority']) if (f === 'platforms' ? facets[f].length : facets[f] !== 'unknown') facet_provenance[f] = provenance(raw.facet_provenance?.[f]);
  // A model cannot mint a meaningful event timestamp merely by copying updated_at.
  let meaningful_activity_at = topic.meaningful_activity_at ?? null;
  let meaningful_event = topic.meaningful_event ?? null;
  if(raw.meaningful_event) {
    const event=raw.meaningful_event;
    if(!['decision','change','incident','delivery'].includes(event.type)) throw new Error('Invalid meaningful event type');
    const source=sources.find(s=>key(s)===key(event.source_ref));
    if(!source?.source_event_at || !allowed.has(key(event.source_ref))) throw new Error('Meaningful event requires verified source event time');
    meaningful_activity_at=source.source_event_at;
    meaningful_event={type:event.type,at:meaningful_activity_at,...provenance({source_refs:[event.source_ref],rationale:event.rationale})};
  }
  const preserveHuman=!human && ['human_stated','human_confirmed'].includes(topic.classification?.authority);
  return { ...organisationDefaults(topic), role:preserveHuman ? topic.role : raw.role, organisation_rules_version:RULES_VERSION,
    purpose:preserveHuman ? topic.purpose || '' : String(raw.purpose || '').slice(0,1000), outcome:preserveHuman ? topic.outcome || '' : String(raw.outcome || '').slice(0,1000),
    boundaries:preserveHuman ? topic.boundaries || '' : String(raw.boundaries || '').slice(0,1000), classification:preserveHuman ? topic.classification : classification,
    broader_topic_id:preserveHuman && topic.role==='lasting_aim' ? null : raw.broader_topic_id || null,
    broader_provenance:raw.broader_topic_id ? provenance(raw.broader_provenance) : null,
    relationships:(raw.relationships || []).map(r => ({ type:r.type, target_topic_id:r.target_topic_id, ...provenance(r) })),
    facets, facet_provenance, meaningful_activity_at, meaningful_event,
  };
}
export function validateOrganisation(topics, evidence = []) {
  const byId = new Map(topics.map(t => [t.id,t]));
  if (byId.size !== topics.length) throw new Error('Duplicate topic identity');

  if(new Set(evidence.map(e=>e.id)).size!==evidence.length || evidence.some(e=>!byId.has(e.topic_id)))throw new Error('Duplicate or dangling evidence identity');
  for (const t of topics) {
    const evidenceKeys = new Set(evidence.filter(e=>e.topic_id===t.id).map(e=>key(e)));
    if (t.role !== undefined && !ROLES.has(t.role)) throw new Error('Invalid organisation role');
    if (t.role === 'lasting_aim' && t.broader_topic_id) throw new Error('Lasting aims must remain separate from product navigation');
    if(t.broader_topic_id && !t.broader_provenance) throw new Error('Broader home requires provenance');
    if(t.organisation_rules_version === RULES_VERSION) {
      const correctionClaim=t.classification?.authority==='human_confirmed' && typeof t.classification?.correction_id==='string';
      if(!t.classification?.source_refs?.length && !correctionClaim)throw new Error('Classified topic requires evidence');
      if(['lasting_aim','product','capability','initiative'].includes(t.role) && !t.purpose?.trim() && !correctionClaim)throw new Error('Subject purpose required');
      if(t.role==='initiative' && !t.outcome?.trim() && !correctionClaim)throw new Error('Initiative outcome required');
      const facets=t.facets;
      if(!facets || !Array.isArray(facets.platforms) || facets.platforms.some(x=>typeof x!=='string') || !['unknown','active','paused','completed','archived'].includes(facets.lifecycle) || !['unknown','low','normal','high','urgent'].includes(facets.priority))throw new Error('Invalid independent facets');
      for(const f of ['platforms','lifecycle','priority'])if((f==='platforms'?facets[f].length:facets[f]!=='unknown') && !t.facet_provenance?.[f])throw new Error('Assessed facet requires provenance');
    }
    if(t.meaningful_activity_at && (!Number.isFinite(Date.parse(t.meaningful_activity_at)) || !t.meaningful_event || t.meaningful_event.at!==t.meaningful_activity_at))throw new Error('Meaningful recency requires event provenance');
    for (const r of t.relationships || []) if (!['related','contributes_to'].includes(r.type) || !byId.has(r.target_topic_id) || r.target_topic_id === t.id) throw new Error('Invalid/dangling topic relationship');
    let cur = t; const seen = new Set();
    while (cur?.broader_topic_id) {
      if (seen.has(cur.id)) throw new Error('Topic hierarchy cycle');
      seen.add(cur.id);
      cur = byId.get(cur.broader_topic_id);
      if (!cur) throw new Error('Dangling broader topic');
      if (cur.role === 'lasting_aim') throw new Error('Use contributes_to for lasting aims');
    }
    for (const p of [t.classification,t.broader_provenance,t.meaningful_event,...(t.relationships || []),...Object.values(t.facet_provenance || {})].filter(Boolean)) {
      if (!AUTHORITIES.has(p.authority) || !Array.isArray(p.source_refs) || p.source_refs.some(r => !evidenceKeys.has(key(r)))) throw new Error('Invalid classification provenance');
    }
  }
  return topics;
}
export function redirectOrganisation(topics, redirects) {
  const resolve = id => { const seen=new Set(); while(redirects.has(id) && !seen.has(id)) { seen.add(id); id=redirects.get(id); } return id; };
  const ids = new Set(topics.map(t=>t.id));
  return topics.map(t=>({ ...t,
    broader_topic_id: t.broader_topic_id && resolve(t.broader_topic_id) !== t.id && ids.has(resolve(t.broader_topic_id)) ? resolve(t.broader_topic_id) : null,
    relationships:(t.relationships || []).map(r=>({...r,target_topic_id:resolve(r.target_topic_id)})).filter(r=>r.target_topic_id !== t.id && ids.has(r.target_topic_id)),
  }));
}
export function treatmentSummary(topics) {
  const counts={}; for (const t of topics) counts[t.role || 'review']=(counts[t.role || 'review'] || 0)+1;
  return { counts, total:topics.length, nested:topics.filter(t=>t.broader_topic_id).length, review:topics.filter(t=>(t.role || 'review')==='review').length,
    representatives:topics.filter(t=>t.role !== 'review').slice(0,15).map(t=>({id:t.id,name:t.name,role:t.role,broader_topic_id:t.broader_topic_id,authority:t.classification?.authority})) };
}

/** Revocation removes derived structure as well as source bytes; surviving subjects return to review. */
export function pruneUnsupportedOrganisation(topics,evidence,{confirmedKinds = new Map()} = {}) {
  const ids=new Set(topics.map(t=>t.id));
  return topics.map(t=>{
    if(!t.role)return t;
    const support=new Set(evidence.filter(e=>e.topic_id===t.id).map(key));
    const supported=p=>p && Array.isArray(p.source_refs) && p.source_refs.length>0 && p.source_refs.every(r=>support.has(key(r)));
    const confirmed=confirmedKinds.get(t.id);
    const actualKind=confirmed && confirmed.id===t.classification?.correction_id && confirmed.role===t.role && t.classification?.authority==='human_confirmed';
    let next={...t};
    if(t.classification?.authority==='human_confirmed' && !actualKind) {
      next.classification={...t.classification,authority:'agent_proposed'};
      delete next.classification.correction_id;
    }
    if(actualKind) {
      next.classification={...t.classification,source_refs:(t.classification.source_refs || []).filter(r=>support.has(key(r)))};
    } else if(t.organisation_rules_version && !supported(t.classification)) {
      next={...next,role:'review',purpose:'',outcome:'',boundaries:'',classification:{authority:'agent_proposed',source_refs:(t.classification?.source_refs || []).filter(r=>support.has(key(r))),rationale:'Classification support changed or was revoked; awaiting current evidence review.'}};
      delete next.organisation_rules_version;
    }
    // Each independent assertion retains only its own currently supported provenance.
    next.relationships=(t.relationships || []).filter(r=>ids.has(r.target_topic_id) && supported(r));
    if(next.broader_topic_id && (!ids.has(next.broader_topic_id) || !supported(next.broader_provenance))) {next.broader_topic_id=null;next.broader_provenance=null;}
    if(!next.broader_topic_id)next.broader_provenance=null;
    for(const facet of ['platforms','lifecycle','priority'])if(next.facet_provenance?.[facet] && !supported(next.facet_provenance[facet])) {next.facets={...next.facets,[facet]:facet==='platforms'?[]:'unknown'};next.facet_provenance={...next.facet_provenance};delete next.facet_provenance[facet];}
    if(next.meaningful_event && !supported(next.meaningful_event)) {next.meaningful_event=null;next.meaningful_activity_at=null;}
    return next;
  });
}
