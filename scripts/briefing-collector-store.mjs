import {open,readFile,writeFile,rename,unlink,stat} from 'node:fs/promises';

/** Recover only a lock whose recorded process is demonstrably gone. Never steal live/ambiguous locks. */
export async function journalLock(file) {
  let handle;
  try {handle=await open(file,'wx',0o600);}
  catch(e) {
    if(e.code!=='EEXIST')throw e;
    const before=await stat(file),pid=Number(await readFile(file,'utf8'));
    if(!Number.isSafeInteger(pid)||pid<1)throw new Error('Ambiguous collector lock requires inspection.');
    try {process.kill(pid,0);throw new Error('Another collector owns this journal.');}
    catch(error) {if(error.code!=='ESRCH')throw error;}
    const after=await stat(file);
    if(before.ino!==after.ino||before.mtimeMs!==after.mtimeMs)throw new Error('Collector lock changed during recovery.');
    await unlink(file);return journalLock(file);
  }
  await handle.writeFile(String(process.pid));
  return async()=>{await handle.close();await unlink(file);};
}
export async function saveJournal(file,value) {
  const temp=file+'.'+process.pid+'.tmp';
  const handle=await open(temp,'w',0o600);
  try {await handle.writeFile(JSON.stringify(value));await handle.sync();}
  finally {await handle.close();}
  await rename(temp,file);
}
export async function loadJournal(file) {
  try {return JSON.parse(await readFile(file,'utf8'));}
  catch(e){if(e.code==='ENOENT')return null;throw e;}
}
