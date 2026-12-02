#!/usr/bin/env bun
// Read-only consumer of Autopilot's certified index; never a sync/cache writer.
import {Database} from 'bun:sqlite';
import {mkdir} from 'node:fs/promises';
import {journalLock,loadJournal,saveJournal} from './briefing-collector-store.mjs';
import {execFileSync} from 'node:child_process';
import path from 'node:path';
import os from 'node:os';
import {dayAt} from './briefing-lib.mjs';
import {briefingIndex,snapshotSourceReader} from './briefing-index.mjs';
import {collect} from './briefing-collector-lib.mjs';

const options={};
for(let i=2;i<process.argv.length;i+=2) {
  if(!process.argv[i].startsWith('--')||process.argv[i+1]===undefined)throw new Error('Expected --option value.');
  options[process.argv[i].slice(2)]=process.argv[i+1];
}
let db,release;
try {
  for(const name of ['cache','state','workspace','since'])if(!options[name])throw new Error(`--${name} required.`);
  const statePath=path.resolve(options.state),directory=path.dirname(statePath);
  // Do not allow private source journals in tracked or potentially tracked files.
  execFileSync('git',['check-ignore','--quiet',statePath],{cwd:process.cwd()});
  if(execFileSync('git',['ls-files','--',statePath],{cwd:process.cwd(),encoding:'utf8'}).trim())throw new Error('Collector state must be untracked.');
  await mkdir(directory,{recursive:true,mode:0o700});
  release=await journalLock(statePath+'.lock');
  const autopilot=process.env.AUTOPILOT_REPO??path.join(os.homedir(),'code/wm/autopilot');
  const {callCapabilityBroker,capabilityClientContextFromEnv}=await import(path.join(autopilot,'src/mcp/capability-client.ts'));
  const context=capabilityClientContextFromEnv();
  const current=await callCapabilityBroker('/api/mcp/wingman/flightdeck',{action:'context'},context);
  const w=current.workspace;
  if(w?.workspaceId!==options.workspace||!w.backendBaseUrl||!w.sourceAppNpub||!current.bot?.npub)throw new Error('Incomplete bound broker context.');
  const partition=[w.backendBaseUrl.replace(/\/$/,''),options.workspace,w.sourceAppNpub,current.bot.npub];
  db=new Database(path.resolve(options.cache),{readonly:true,strict:true});
  const {readCacheAuthority}=await import(path.join(autopilot,'src/heartbeat/record-cache-review.ts'));
  const index=briefingIndex(db,partition,options.since,readCacheAuthority),fence=index.fence,readIndex=index.readIndex;
  const pinned=fence();
  const binding={workspace:options.workspace,day:options.day??dayAt(),since:options.since,
    plan:'unfinished-or-recent-task-linked-and-recent-thread-full-snapshot-v3',...pinned};
  let networkRequests=0,snapshotPages=0;
  async function liveRequest(route) {
    networkRequests++;
    const url=partition[0]+route;
    const signed=await callCapabilityBroker('/api/mcp/capabilities/nip98',{url,method:'GET'},context);
    const response=await fetch(url,{headers:{authorization:signed.token,'x-flightdeck-pg-app-npub':w.sourceAppNpub,accept:'application/json'},signal:AbortSignal.timeout(30000),redirect:'error'});
    const reader=response.body.getReader();let size=0;const chunks=[];
    try {for(;;){const {done,value}=await reader.read();if(done)break;size+=value.length;if(size>1024*1024)throw new Error('Source exceeds one MiB page bound; no truncation.');chunks.push(value);}}
    finally {await reader.cancel();}
    const body=JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if(!response.ok) {
      const seconds=Number(response.headers.get('retry-after'));
      throw Object.assign(new Error(`Source request refused (${response.status}).`),{status:response.status,
        retryAfterMs:body.rateLimit?.retryAfterMs??body.retryAfterMs??(response.status===429?Math.max(60000,seconds*1000):0)});
    }
    return body;
  }
  const request=snapshotSourceReader(index,options.workspace,liveRequest,()=>snapshotPages++);
  const result=await collect({binding,fence,readIndex,request,maxRequests:Number(options['max-requests']??20),
    load:()=>loadJournal(statePath),save:value=>saveJournal(statePath,value)});
  console.log(JSON.stringify({...result,statePath,networkRequests,snapshotPages}));
  if(!result.selectedSourcesComplete)process.exitCode=2;
} catch(e) {console.error(JSON.stringify({selectedSourcesComplete:false,publicationReady:false,error:e.message,retryAfterMs:e.retryAfterMs??0}));process.exitCode=1;}
finally {db?.close();await release?.();}
