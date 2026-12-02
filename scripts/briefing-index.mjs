import {canonical,sha} from './briefing-lib.mjs';
import {safeChannel} from './briefing-collector-lib.mjs';
const unfinished = "json_extract(payload,'$.state') IN ('new','ready','in_progress','review','blocked','backlog')";
const authority = `NOT EXISTS(SELECT 1 FROM access a WHERE a.generation=r.generation AND a.family=r.family AND a.status='lost'
  AND (a.resource_kind='' OR a.resource_kind=r.resource_kind)
  AND (a.kind='workspace' OR (a.kind='channel' AND a.resource=r.channel) OR (a.kind='scope' AND a.resource=r.scope)))`;

/** A fork is entirely live: channel authority and both revision reads cannot surround live bodies with stale headers. */
export function snapshotSourceReader(index,workspace,live,onSnapshot=()=>{}) {
  return async (route,{source})=>{
    const fork=source?.family==='thread'&&index.snapshotRequest(`/api/v4/flightdeck-pg/workspaces/${workspace}/threads/${source.id}`)===null;
    const body=fork?null:index.snapshotRequest(route);
    if(body===null)return live(route);
    onSnapshot();return body;
  };
}

/** Consumes the existing heartbeat schema through an externally opened read-only connection. */
export function briefingIndex(db,partition,since,readAuthority) {
  function meta() {
    const m=db.query('SELECT partition,state FROM meta WHERE id=1').get();
    if(m?.partition!==JSON.stringify(partition))throw new Error('Certified cache identity partition mismatch.');
    const s=JSON.parse(m.state);
    if(!s.available||!s.certified||!s.snapshotDone||!s.handoverDone||!s.cursor||!s.epoch||
      db.query("SELECT 1 FROM ack_intents WHERE generation=? AND status='pending' LIMIT 1").get(s.generation)||
      (readAuthority?readAuthority(db,s).unavailable:db.query("SELECT 1 FROM access WHERE generation=? AND status='lost' LIMIT 1").get(s.generation)))throw new Error('Current heartbeat index is uncertified or has unavailable authority; existing sync owner must refresh it.');
    if(!['task','task_comment','thread','message'].every(f=>s.partitions.includes(f)))throw new Error('Certified index lacks required source families.');
    return s;
  }
  return {
    fence() {const s=meta();return {authority:sha(canonical([partition,s.epoch,s.accessRevision,s.available])),checkpoint:sha(canonical(s))};},
    readIndex(cursor,limit) {
      const s=meta(),after=cursor?JSON.parse(cursor):['','',''];
      const rows=db.query(`SELECT r.family,r.id,r.channel,r.updated FROM rows r WHERE r.generation=? AND r.operation='upsert'
        AND ((family='task' AND (${unfinished} OR updated>=?)) OR (family='thread' AND (updated>=? OR id IN (
          SELECT json_extract(payload,'$.thread_id') FROM rows WHERE generation=? AND family='task' AND operation='upsert' AND (${unfinished} OR updated>=?)))))
        AND ${authority}
        AND (updated,family,id)>(?,?,?) ORDER BY updated,family,id LIMIT ?`).all(s.generation,since,since,s.generation,since,...after,limit+1);
      const selected=rows.slice(0,limit),last=selected.at(-1);
      const included=[],excluded=[];
      for(const ref of selected) {
        const ch=db.query("SELECT payload FROM rows WHERE generation=? AND family='channel' AND id=? AND operation='upsert'").get(s.generation,ref.channel);
        if(!ch)throw new Error('Indexed source channel unavailable; privacy cannot be verified.');
        if(safeChannel(JSON.parse(ch.payload),partition[1]))included.push(ref);
        else excluded.push({family:ref.family,id:ref.id,reason:'excluded-channel'});
      }
      return {rows:included,excluded,terminalVerified:true,nextCursor:rows.length>limit?JSON.stringify([last.updated,last.family,last.id]):null};
    },
    /** Exact full payloads, never review excerpts. Fork transcripts defer to the live effective-lineage route. */
    snapshotRequest(route) {
      const s=meta(),url=new URL(route,'https://snapshot.invalid'),base=`/api/v4/flightdeck-pg/workspaces/${partition[1]}/`;
      if(!url.pathname.startsWith(base))throw new Error('Snapshot workspace boundary mismatch.');
      const segments=url.pathname.slice(base.length).split('/');
      function one(family,id) {
        const row=db.query(`SELECT payload FROM rows r WHERE generation=? AND family=? AND id=? AND operation='upsert' AND ${authority}`).get(s.generation,family,id);
        if(!row)throw new Error('Full certified source payload unavailable.');
        const value=JSON.parse(row.payload);
        if(value.id!==id||value.workspace_id!==partition[1])throw new Error('Full source identity mismatch.');
        return value;
      }
      if(segments.length===2) {
        const family={tasks:'task',threads:'thread',channels:'channel'}[segments[0]];
        if(!family)throw new Error('Unsupported snapshot source.');
        const value=one(family,segments[1]);
        if(family==='thread'&&value.parent_thread_id)return null;
        return {[family]:value};
      }
      let family,parent,field,envelope;
      if(segments[0]==='tasks'&&segments[2]==='comments') {family='task_comment';parent=segments[1];field='task_id';envelope='comments';}
      else if(segments[0]==='channels'&&segments[2]==='messages') {
        parent=url.searchParams.get('thread_id');const thread=one('thread',parent);
        if(thread.channel_id!==segments[1])throw new Error('Snapshot transcript channel mismatch.');
        if(thread.parent_thread_id)return null;
        family='message';field='thread_id';envelope='messages';
      } else throw new Error('Unsupported snapshot page.');
      const cursor=url.searchParams.get('cursor'),after=cursor?JSON.parse(Buffer.from(cursor,'base64url').toString('utf8')):['',''];
      const limit=Number(url.searchParams.get('limit'));
      if(!Number.isSafeInteger(limit)||limit<1||limit>100)throw new Error('Invalid snapshot page bound.');
      const rows=db.query(`SELECT payload FROM rows r WHERE generation=? AND family=? AND operation='upsert'
        AND json_extract(payload,'$.${field}')=? AND (json_extract(payload,'$.created_at'),id)>(?,?) AND ${authority}
        ORDER BY json_extract(payload,'$.created_at'),id LIMIT ?`).all(s.generation,family,parent,...after,limit+1);
      const values=[];let bytes=0;
      for(const row of rows.slice(0,limit)) {
        const size=Buffer.byteLength(row.payload);
        if(size>900000)throw new Error('One certified source body exceeds page bound; no truncation.');
        if(bytes+size>900000)break;
        const value=JSON.parse(row.payload);bytes+=size;
        if(family==='message')Object.assign(value,{effective_thread_id:parent,owning_thread_id:parent,inherited:false,read_only:Boolean(value.deleted_at)});
        values.push(value);
      }
      const last=values.at(-1),next=rows.length>values.length?Buffer.from(JSON.stringify([last.created_at,last.id])).toString('base64url'):null;
      return {[envelope]:values,next_cursor:next,terminalVerified:true,complete:true,...(family==='message'?{effective_transcript:true}:{})};
    },
  };
}
