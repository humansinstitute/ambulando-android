import path from 'node:path';
import os from 'node:os';
/** Supported Autopilot broker client preserves typed retryAfterMs, without exporting credentials. */
export async function createBrokerSigner({minIntervalMs = 1000} = {}) {
  const repo=process.env.AUTOPILOT_REPO || path.join(os.homedir(),'code/wm/autopilot');
  const {buildBotCryptoAuthHeader,resolveCapabilityBrokerUrl}=await import(path.join(repo,'clis/lib/auth.ts'));
  let next=0,queue=Promise.resolve();
  return async (url,method,bodyBytes)=>{
    const turn=queue.then(async()=>{const delay=Math.max(0,next-Date.now());if(delay)await new Promise(r=>setTimeout(r,Math.min(delay,60000)));next=Date.now()+minIntervalMs;});
    queue=turn.catch(()=>{});await turn;
    return {authorization:await buildBotCryptoAuthHeader(resolveCapabilityBrokerUrl(),url,method,bodyBytes ? JSON.parse(Buffer.from(bodyBytes).toString('utf8')) : undefined)};
  };
}
