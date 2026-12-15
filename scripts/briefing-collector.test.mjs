import {test} from 'node:test';
import assert from 'node:assert/strict';
import {collect,safeChannel} from './briefing-collector-lib.mjs';

const binding={day:'2026-12-02',since:'2026-11-28T00:00:00Z',workspace:'w',authority:'a',checkpoint:'c'};
function fixture(family='task') {
  let state=null,clock=1000;const calls=[];
  const ref={family,id:'r',channel:'ch'};
  const header={id:'r',workspace_id:'w',channel_id:'ch',row_version:1,activity_version:2,updated_at:'2026-12-02T00:00:00Z'};
  const row=id=>({id,workspace_id:'w',channel_id:'ch',task_id:'r',thread_id:'r',body:'Full source body'});
  const f={binding,load:async()=>structuredClone(state),save:async s=>{state=structuredClone(s);},
    fence:async()=>({authority:'a',checkpoint:'c'}),now:()=>clock,
    readIndex:async()=>({rows:[ref],nextCursor:null}),
    request:async path=>{calls.push(path);if(path.endsWith('/channels/ch'))return {channel:{id:'ch',kind:'channel',workspace_id:'w'}};
      if(path.endsWith('/r'))return {[family]:header};
      return family==='task'?{comments:[row('one')],next_cursor:null}:{messages:[row('one')],effective_transcript:true,next_cursor:null};}};
  return {f,calls,header,row,get state(){return state;},setClock:v=>clock=v};
}
test('full task and thread reads are separate from publication readiness',async()=>{
  for(const kind of ['task','thread']){const x=fixture(kind),r=await collect(x.f);assert.equal(r.selectedSourcesComplete,true);assert.equal(r.publicationReady,false);assert.equal(x.state.sources[`${kind}:r`].pages[0][0].body,'Full source body');}
});
test('budget restart retains terminal page and completes final revision check without redownload',async()=>{
  const x=fixture();let r=await collect({...x.f,maxRequests:3});assert.equal(r.completed,0);assert.equal(x.state.sources['task:r'].terminal,true);
  r=await collect(x.f);assert.equal(r.completed,1);assert.equal(x.calls.filter(p=>p.includes('/comments?')).length,1);
});
test('interrupted paginated body resumes exact cursor and retains first page',async()=>{
  const x=fixture(),base=x.f.request;x.f.request=async p=>p.includes('/comments?')?(x.calls.push(p),p.includes('cursor=next')?{comments:[x.row('two')]}:{comments:[x.row('one')],next_cursor:'next'}):base(p);
  await collect({...x.f,maxRequests:3});assert.equal(x.state.sources['task:r'].cursor,'next');
  const r=await collect(x.f);assert.equal(r.completed,1);assert.equal(x.state.sources['task:r'].pages.length,2);assert.equal(x.calls.filter(p=>p.includes('/comments?')&&!p.includes('cursor=')).length,1);
});
test('first rate limit preserves prior page and prevents cascade and early restart',async()=>{
  const x=fixture(),base=x.f.request;let limited=true;
  x.f.request=async p=>{if(p.includes('/comments?')){x.calls.push(p);if(limited)throw Object.assign(new Error('limited'),{retryAfterMs:5000,status:429});}return base(p);};
  await collect(x.f);assert.equal(x.calls.length,3);assert.equal(x.state.notBefore,6000);
  await collect(x.f);assert.equal(x.calls.length,3);
  x.setClock(6001);limited=false;assert.equal((await collect(x.f)).completed,1);
});
test('first denial stops all sources and stays blocked on restart',async()=>{
  const x=fixture();x.f.request=async p=>{x.calls.push(p);throw Object.assign(new Error('denied'),{status:403});};
  await collect(x.f);await collect(x.f);assert.equal(x.calls.length,1);assert.match(x.state.blocker,/denied/);
});
test('authority, checkpoint, since and day changes cannot reuse journal',async()=>{
  for(const field of ['authority','checkpoint','since','day']){const x=fixture();await collect({...x.f,maxRequests:1});const calls=x.calls.length;
    const value=field==='since'?'2026-11-29T00:00:00Z':field==='day'?'2026-12-03':'changed';
    await assert.rejects(()=>collect({...x.f,binding:{...binding,[field]:value}}),/changed/);assert.equal(x.calls.length,calls);}
});
test('checkpoint change during a request never commits returned source',async()=>{
  const x=fixture();let count=0;x.f.fence=async()=>({authority:'a',checkpoint:++count>4?'new':'c'});
  const r=await collect(x.f);assert.equal(r.selectedSourcesComplete,false);assert.equal(x.calls.length,1);assert.match(r.blocker,/checkpoint changed/);
});
test('saturated directories and oversized bodies fail closed',async()=>{
  const x=fixture();x.f.readIndex=async()=>({rows:Array.from({length:100},(_,i)=>({family:'task',id:String(i),channel:'ch'})),nextCursor:null});
  assert.match((await collect(x.f)).blocker,/saturated/);assert.equal(x.calls.length,0);
  const y=fixture();y.header.description='a'.repeat(1000);assert.match((await collect({...y.f,maxPageBytes:500})).blocker,/byte bound/);
});
test('source saturation, repeated cursor, cross-channel body and changed revision stop immediately',async()=>{
  for(const mode of ['saturation','repeat','boundary','revision']) {
    const x=fixture(),base=x.f.request;let n=0;
    x.f.request=async p=>{if(p.includes('/comments?')){x.calls.push(p);if(mode==='saturation')return {comments:Array.from({length:100},(_,i)=>x.row(String(i)))};
      if(mode==='repeat')return {comments:[x.row(String(n++))],next_cursor:'same'};
      if(mode==='boundary')return {comments:[{...x.row('one'),channel_id:'other'}]};}
      const b=await base(p);if(mode==='revision'&&p.endsWith('/r')&&++n>1)return {task:{...x.header,row_version:2}};return b;};
    const r=await collect(x.f);assert.equal(r.selectedSourcesComplete,false);assert.ok(r.blocker,mode);
  }
});
test('source change between wakes preserves downloaded evidence but refuses mixed revision',async()=>{
  const x=fixture();await collect({...x.f,maxRequests:3});x.header.activity_version++;
  const r=await collect(x.f);assert.match(r.blocker,/Source changed/);assert.equal(x.calls.filter(p=>p.includes('/comments?')).length,1);
});
test('Notes to Self is rejected before source body read',async()=>{
  const x=fixture();x.f.request=async p=>{x.calls.push(p);return {channel:{workspace_id:'w',kind:'dm',participant_npubs:['same']}};};
  assert.match((await collect(x.f)).blocker,/Excluded/);assert.equal(x.calls.length,1);assert.equal(safeChannel({workspace_id:'w',kind:'channel',name:'Notes to Self'},'w'),false);
});
test('effective inherited lineage retains ancestor ownership and rejects spoofed boundaries',async()=>{
  for(const valid of [true,false]) {
    const x=fixture('thread'),base=x.f.request;
    x.f.request=async p=>p.includes('/messages?')?{effective_transcript:true,messages:[{...x.row('ancestor'),thread_id:'parent',owning_thread_id:'parent',effective_thread_id:valid?'r':'other',inherited:true,read_only:true}]}:base(p);
    assert.equal((await collect(x.f)).selectedSourcesComplete,valid);
  }
});
test('only a bound v1 effective transcript can end at exactly 100 with an explicit null cursor',async()=>{
  for(const override of [{},{next_cursor:undefined},{cursor_semantics:null},{thread_id:'other'},{has_more:true}]) {
    const x=fixture('thread'),read=x.f.request;
    x.f.request=async path=>path.includes('/messages?')?{
      messages:Array.from({length:100},(_,i)=>x.row(String(i))),effective_transcript:true,
      thread_id:'r',channel_id:'ch',cursor_semantics:{version:1,order:'created_at ASC, id ASC'},
      next_cursor:null,...override
    }:read(path);
    assert.equal((await collect(x.f)).selectedSourcesComplete,Object.keys(override).length===0);
  }
});
