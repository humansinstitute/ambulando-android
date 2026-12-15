import {canonical, sha, active, date} from './briefing-lib.mjs';

const PAGE = 100;
const bounded = (v, n) => { if (Buffer.byteLength(canonical(v)) > n) throw new Error('Collector byte bound exceeded; source was not truncated.'); return v; };
const same = (a,b) => canonical(a) === canonical(b);
const revision = r => canonical([r.row_version, r.activity_version, r.updated_at]);
const key = r => `${r.family}:${r.id}`;
export function safeChannel(c, workspace) {
  return c && c.workspace_id === workspace && active(c) && !/notes? to self/i.test(c.name ?? '') &&
    (c.kind === 'channel' || c.kind === 'dm' && Array.isArray(c.participant_npubs) && new Set(c.participant_npubs).size >= 2);
}
export function receipt(state) {
  const sources = Object.values(state.sources);
  return {schema:'ambulando.briefing.collection', schema_version:1, binding:state.binding,
    selectedSourcesComplete:state.indexDone && sources.every(s => s.done) && !state.blocker,
    narrativeReviewed:false, publicationReady:false,
    limitations:['Indexed task/thread selection only; summaries are leads, not reviewed narrative.',
      'Saved Goals require current app-owned authority/read evidence; legacy File rows do not establish current Goals coverage.',
      'Linked Docs/Files and sources outside the selected task/thread plan require independent full reads.'],
    selected:sources.length, completed:sources.filter(s=>s.done).length,
    indexDone:state.indexDone, excluded:state.excluded??[], retryAfterMs:Math.max(0,state.notBefore-Date.now()), blocker:state.blocker ?? null};
}

/** One sequential request at a time. save() must atomically persist the entire journal.
 * readIndex() reads an already-certified index; this helper never syncs or writes that cache.
 * A page is committed with its continuation, so process death replays at most one GET.
 */
export async function collect({binding, load, save, fence, readIndex, request, maxRequests=20, maxSteps=100,
  maxPageBytes=1024*1024, maxJournalBytes=64*1024*1024, now=()=>Date.now()}) {
  date(binding.day);
  if (!Number.isFinite(Date.parse(binding.since)) || !binding.workspace || !binding.authority || !binding.checkpoint) throw new Error('Exact collection binding required.');
  for (const [n,v,max] of [['requests',maxRequests,100],['steps',maxSteps,1000],['page bytes',maxPageBytes,4*1024*1024],['journal bytes',maxJournalBytes,128*1024*1024]])
    if(!Number.isSafeInteger(v)||v<1||v>max) throw new Error(`Invalid collector ${n} bound.`);
  let s=await load();
  if(s && !same(s.binding,binding)) throw new Error('Collector authority/checkpoint/plan changed; preserve journal and start a new collection.');
  s ??= {schema:1,binding,indexCursor:null,indexCursors:[],indexDone:false,sources:{},excluded:[],notBefore:0,blocker:null};
  const persist=()=>save(bounded(s,maxJournalBytes));
  const assertFence=async()=>{if(!same(await fence(),{authority:binding.authority,checkpoint:binding.checkpoint}))throw new Error('Collector authority/checkpoint changed.');};
  await assertFence();
  if(s.notBefore>now() || s.blocker) return receipt(s);
  let calls=0,steps=0;
  const budget=Object.assign(new Error('Collection budget exhausted; resume journal.'),{budget:true});
  const get=async (path,source)=>{
    if(calls>=maxRequests)throw budget;
    await assertFence(); calls++;
    const b=bounded(await request(path,{source}),maxPageBytes);
    await assertFence(); return b;
  };
  const record=(b,field,ref)=>{
    const r=b?.[field];
    if(!r||r.id!==ref.id||r.workspace_id!==binding.workspace||r.channel_id!==ref.channel||!active(r))throw new Error('Selected source boundary/access changed.');
    return r;
  };
  try {
    while(!s.indexDone && steps++<maxSteps) {
      await assertFence();
      const page=bounded(await readIndex(s.indexCursor,PAGE),maxPageBytes);
      await assertFence();
      if(!Array.isArray(page.rows)||page.rows.length>PAGE||page.partial||page.complete===false||
        page.nextCursor!==null&&typeof page.nextCursor!=='string'||page.nextCursor!==null&&s.indexCursors.includes(page.nextCursor)||
        page.rows.length===PAGE&&!page.nextCursor&&!page.terminalVerified)throw new Error('Incomplete or saturated index page.');
      for(const ref of page.rows) {
        if(!['task','thread'].includes(ref.family)||!ref.id||!ref.channel)throw new Error('Invalid indexed source reference.');
        if(s.sources[key(ref)])throw new Error('Duplicate indexed source.');
        s.sources[key(ref)]={ref,header:null,pages:[],cursor:null,cursors:[],done:false};
      }
      s.indexCursor=page.nextCursor; s.indexDone=page.nextCursor===null;
      if(page.nextCursor)s.indexCursors.push(page.nextCursor);
      s.excluded.push(...(page.excluded??[]));
      await persist();
    }
    if(!s.indexDone)return receipt(s);
    for(const source of Object.values(s.sources)) {
      if(source.done)continue;
      if(steps++>=maxSteps)break;
      const r=source.ref,root=`/api/v4/flightdeck-pg/workspaces/${binding.workspace}`;
      const {channel}=await get(`${root}/channels/${r.channel}`,r);
      if(!safeChannel(channel,binding.workspace))throw new Error('Excluded or unavailable source channel.');
      const path=`${root}/${r.family==='task'?'tasks':'threads'}/${r.id}`;
      const header=record(await get(path,r),r.family,r);
      if(header.row_version===undefined||header.updated_at===undefined)throw new Error('Selected source has no revision binding.');
      if(source.header&&!same(revision(source.header),revision(header)))throw new Error('Source changed during interrupted collection; start a new collection.');
      source.header=header;
      if(source.terminal) { source.done=true;await persist();continue; }
      while(!source.done) {
        const query=`limit=${PAGE}${source.cursor?`&cursor=${encodeURIComponent(source.cursor)}`:''}`;
        const page=await get(r.family==='task'?`${path}/comments?${query}`:
          `${root}/channels/${r.channel}/messages?thread_id=${r.id}&effective_transcript=true&${query}`,r);
        const rows=page[r.family==='task'?'comments':'messages'],next=page.next_cursor??null;
        // NStack v1 reads limit + 1. An explicit null cursor proves the final
        // page even at the limit. Missing cursors on full pages remain unsafe.
        const transcriptEnd=r.family==='thread'&&page.thread_id===r.id&&page.channel_id===r.channel&&
          page.cursor_semantics?.version===1&&page.cursor_semantics.order==='created_at ASC, id ASC'&&
          page.next_cursor===null;
        if(!Array.isArray(rows)||rows.length>PAGE||page.partial===true||page.complete===false||
          r.family==='thread'&&page.effective_transcript!==true||
          (!next&&(page.has_more||rows.length===PAGE&&!page.terminalVerified&&!transcriptEnd))||next&&(source.cursors.includes(next)||next===source.cursor||!rows.length))throw new Error('Incomplete, saturated or repeated source page.');
        const seen=new Set(source.pages.flatMap(p=>p.map(v=>v.id)));
        for(const row of rows) {
          if(!row.id||seen.has(row.id)||row.workspace_id!==binding.workspace||row.channel_id!==r.channel||
            r.family==='task'&&row.task_id!==r.id||r.family==='thread'&&
            ((row.effective_thread_id??row.thread_id)!==r.id||row.thread_id!==r.id&&!(row.inherited===true&&row.read_only===true)))throw new Error('Duplicate or cross-boundary source body.');
          seen.add(row.id);
        }
        source.pages.push(rows);source.cursor=next;if(next)source.cursors.push(next);
        // Terminal page is durable before the final revision check, too.
        source.terminal=next===null; await persist();
        if(source.terminal) {
          const current=record(await get(path,r),r.family,r);
          if(revision(current)!==revision(source.header))throw new Error('Source changed during collection.');
          source.done=true;await persist();
        }
      }
    }
    await assertFence();
  } catch(e) {
    if(!e.budget) {
      const delay=e.retryAfterMs??e.body?.rateLimit?.retryAfterMs??e.body?.retryAfterMs;
      if(e.status===429||Number.isFinite(delay)&&delay>0) s.notBefore=now()+Math.max(1000,Number.isFinite(delay)?delay:60000);
      else s.blocker=String(e.message).slice(0,500);
    }
    await persist();
  }
  return receipt(s);
}
