import {test} from 'node:test';
import assert from 'node:assert/strict';
import {Database} from 'bun:sqlite';
import {mkdtemp,rm,writeFile,readFile} from 'node:fs/promises';
import {tmpdir,homedir} from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import {briefingIndex,snapshotSourceReader} from './briefing-index.mjs';
import {collect} from './briefing-collector-lib.mjs';
import {journalLock,loadJournal,saveJournal} from './briefing-collector-store.mjs';
const {readCacheAuthority}=await import(path.join(process.env.AUTOPILOT_REPO??path.join(homedir(),'code/wm/autopilot'),'src/heartbeat/record-cache-review.ts'));

test('real SQLite indexed paging is read-only, privacy filtered, includes task-linked old threads and fences mutations',async()=>{
  const directory=await mkdtemp(path.join(tmpdir(),'briefing-index-test-')),file=path.join(directory,'cache.sqlite');
  let writer,reader;
  try {
    writer=new Database(file);writer.exec(`CREATE TABLE meta(id INTEGER,partition TEXT,state TEXT);CREATE TABLE ack_intents(generation TEXT,status TEXT);CREATE TABLE access(generation TEXT,status TEXT,family TEXT,kind TEXT,resource TEXT,resource_kind TEXT);
      CREATE TABLE rows(generation TEXT,family TEXT,id TEXT,channel TEXT,updated TEXT,active INTEGER,operation TEXT,payload TEXT,scope TEXT,resource_kind TEXT);
      CREATE INDEX review_rows ON rows(generation,operation,updated,family,id);`);
    const partition=['https://example.test','w','app','bot'],state={generation:'g',available:true,certified:true,snapshotDone:true,handoverDone:true,cursor:'100',epoch:'e',partitions:['task','task_comment','thread','message']};
    writer.query('INSERT INTO meta VALUES(1,?,?)').run(JSON.stringify(partition),JSON.stringify(state));
    const put=(family,id,channel,updated,active,payload={})=>writer.query('INSERT INTO rows(generation,family,id,channel,updated,active,operation,payload) VALUES(?,?,?,?,?,?,?,?)').run('g',family,id,channel,updated,active,'upsert',JSON.stringify(payload));
    put('channel','ch',null,'2026-11-01',0,{id:'ch',kind:'channel',workspace_id:'w'});
    put('channel','private',null,'2026-11-01',0,{id:'private',kind:'dm',participant_npubs:['bot'],workspace_id:'w'});
    for(let i=0;i<103;i++)put('task',String(i).padStart(3,'0'),'ch','2026-11-01',1,{thread_id:'old',state:'in_progress'});
    put('thread','old','ch','2026-11-01',0);put('task','secret','private','2026-12-01',1);
    put('thread','cold','ch','2026-11-01',0);
    put('task','closed','ch','2026-11-01',1,{state:'done'});
    put('task','archived','ch','2026-11-01',1,{state:'archive'});
    reader=new Database(file,{readonly:true});const index=briefingIndex(reader,partition,'2026-11-28',readCacheAuthority);
    const pinned=index.fence(),first=index.readIndex(null,100),second=index.readIndex(first.nextCursor,100);
    assert.equal(first.rows.length,100);assert.equal(second.rows.length,4);assert.equal(second.excluded.length,1);assert.equal(second.nextCursor,null);
    assert.ok([...first.rows,...second.rows].some(r=>r.id==='old'));assert.ok(![...first.rows,...second.rows].some(r=>r.id==='cold'));
    assert.ok(![...first.rows,...second.rows].some(r=>['closed','archived'].includes(r.id)));
    writer.query('INSERT INTO access VALUES(?,?,?,?,?,?)').run('g','lost','task','scope','deleted-scope','');
    put('scope','deleted-scope',null,'2026-11-01',0,{});writer.query("UPDATE rows SET operation='delete' WHERE family='scope'").run();
    assert.deepEqual(readCacheAuthority(reader,state),{unavailable:0,deletedPartitions:1});assert.deepEqual(index.fence(),pinned);
    // Full bodies exceed heartbeat's 1000-character excerpts and survive page/restart without slicing.
    const header={id:'000',workspace_id:'w',channel_id:'ch',thread_id:'old',state:'in_progress',row_version:1,updated_at:'2026-12-01',description:'d'.repeat(6000)};
    writer.query("UPDATE rows SET payload=? WHERE family='task' AND id='000'").run(JSON.stringify(header));
    writer.query("UPDATE rows SET payload=? WHERE family='thread' AND id='old'").run(JSON.stringify({id:'old',workspace_id:'w',channel_id:'ch',row_version:1,updated_at:'2026-12-01',parent_thread_id:null}));
    for(let i=0;i<101;i++)put('task_comment',String(i).padStart(3,'0'),'ch','2026-12-01',1,{id:String(i).padStart(3,'0'),task_id:'000',channel_id:'ch',workspace_id:'w',created_at:'2026-12-01',body:'b'.repeat(5000)});
    const root='/api/v4/flightdeck-pg/workspaces/w';
    assert.equal(index.snapshotRequest(root+'/tasks/000').task.description.length,6000);
    const comments=index.snapshotRequest(root+'/tasks/000/comments?limit=100');assert.equal(comments.comments.length,100);assert.equal(comments.comments[0].body.length,5000);assert.ok(comments.next_cursor);
    assert.equal(index.snapshotRequest(root+'/tasks/000/comments?limit=100&cursor='+comments.next_cursor).comments.length,1);
    assert.equal(index.snapshotRequest(root+'/channels/ch/messages?thread_id=old&limit=100').effective_transcript,true);
    writer.query("UPDATE rows SET operation='delete' WHERE family='task_comment' AND id='100'").run();
    const exact=index.snapshotRequest(root+'/tasks/000/comments?limit=100');assert.equal(exact.comments.length,100);assert.equal(exact.next_cursor,null);assert.equal(exact.terminalVerified,true);
    writer.query("UPDATE rows SET payload=json_set(payload,'$.state','done') WHERE family='task' AND id!='000'").run();
    let journal=null,operations=0;
    const result=await collect({binding:{workspace:'w',day:'2026-12-02',since:'2026-11-28',...index.fence()},
      load:async()=>journal,save:async value=>{journal=structuredClone(value);},fence:index.fence,readIndex:index.readIndex,
      request:async route=>{operations++;const body=index.snapshotRequest(route);assert.notEqual(body,null);return body;}});
    assert.equal(result.selectedSourcesComplete,true);assert.equal(result.selected,2);assert.equal(operations,8);
    assert.equal(journal.sources['task:000'].pages[0][0].body.length,5000);
    writer.query("UPDATE rows SET payload=? WHERE family='thread' AND id='old'").run(JSON.stringify({id:'old',workspace_id:'w',channel_id:'ch',parent_thread_id:'parent',row_version:1}));
    assert.equal(index.snapshotRequest(root+'/channels/ch/messages?thread_id=old&limit=100'),null);
    let forkJournal=null,liveCalls=[],headers=0;
    const forkResult=await collect({binding:{workspace:'w',day:'2026-12-02',since:'2026-11-28',...index.fence()},
      load:async()=>forkJournal,save:async value=>{forkJournal=structuredClone(value);},fence:index.fence,
      readIndex:async()=>({rows:[{family:'thread',id:'old',channel:'ch'}],nextCursor:null}),
      request:snapshotSourceReader(index,'w',async route=>{
        liveCalls.push(route);
        if(route.endsWith('/channels/ch'))return {channel:{id:'ch',workspace_id:'w',kind:'channel'}};
        if(route.endsWith('/threads/old'))return {thread:{id:'old',workspace_id:'w',channel_id:'ch',row_version:++headers,updated_at:'2026-12-01'}};
        return {effective_transcript:true,messages:[{id:'ancestor',workspace_id:'w',channel_id:'ch',thread_id:'parent',effective_thread_id:'old',inherited:true,read_only:true,body:'complete ancestor'}]};
      })});
    assert.equal(liveCalls.length,4);assert.equal(forkResult.selectedSourcesComplete,false);assert.match(forkResult.blocker,/Source changed/);
    assert.throws(()=>reader.exec('DELETE FROM rows'),/readonly|read-only/i);
    assert.throws(()=>briefingIndex(reader,['wrong',...partition.slice(1)],'2026-11-28').fence(),/partition mismatch/);
    state.cursor='101';writer.query('UPDATE meta SET state=?').run(JSON.stringify(state));assert.notDeepEqual(index.fence(),pinned);
    state.certified=false;writer.query('UPDATE meta SET state=?').run(JSON.stringify(state));assert.throws(()=>index.fence(),/uncertified/);
  } finally {reader?.close();writer?.close();await rm(directory,{recursive:true,force:true});}
});
test('process death after committed page recovers dead lock and exact durable page',async()=>{
  const directory=await mkdtemp(path.join(tmpdir(),'briefing-journal-test-')),file=path.join(directory,'journal.json');
  try {
    const module=new URL('./briefing-collector-store.mjs',import.meta.url).href;
    const result=spawnSync('bun',['-e',`import {journalLock,saveJournal} from ${JSON.stringify(module)};await journalLock(${JSON.stringify(file+'.lock')});await saveJournal(${JSON.stringify(file)},{cursor:'next',pages:[{body:'complete private body'}]});process.kill(process.pid,'SIGKILL');`]);
    assert.equal(result.signal,'SIGKILL');
    const release=await journalLock(file+'.lock');
    assert.deepEqual(await loadJournal(file),{cursor:'next',pages:[{body:'complete private body'}]});
    await assert.rejects(()=>journalLock(file+'.lock'),/Another collector/);await release();
    await writeFile(file+'.lock','ambiguous');await assert.rejects(()=>journalLock(file+'.lock'),/inspection/);
  } finally {await rm(directory,{recursive:true,force:true});}
});
