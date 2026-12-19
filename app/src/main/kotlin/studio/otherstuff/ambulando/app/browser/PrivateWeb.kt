package studio.otherstuff.ambulando.app.browser

import androidx.webkit.WebViewCompat
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import studio.otherstuff.ambulando.core.browser.*

internal const val SITE_POLICY = """<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; media-src blob: data:; base-uri 'none'; form-action 'none'; frame-src 'none'; connect-src 'none'; worker-src 'none'">"""

private const val FETCH = """
(() => {
  if (top !== window) return;
  for (const key of ['RTCPeerConnection','webkitRTCPeerConnection','WebTransport']) {
    Object.defineProperty(window,key,{value:undefined});
  }
  let sequence = 0;
  const pending = new Map(), bridge = window.privateHTTPS;
  bridge.onmessage = event => {
    const response = JSON.parse(event.data), waiter = pending.get(response.id);
    if (!waiter) return;
    pending.delete(response.id);
    clearTimeout(waiter.timer);
    if (!response.status) return waiter.reject(new TypeError('Private request denied or failed'));
    try {
      const data = waiter.head || [204,205,304].includes(response.status) ? null :
        Uint8Array.from(atob(response.body), c=>c.charCodeAt(0));
      waiter.resolve(new Response(data,{status:response.status,headers:response.headers}));
    } catch(e) { waiter.reject(e); }
  };
  // Preserve local blob exports without allowing a page network fetch, even under connect-src none.
  const blobs = new Map();
  const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL);
  URL.createObjectURL = value => {
    const url = create(value);
    if (value instanceof Blob) blobs.set(url,value);
    return url;
  };
  URL.revokeObjectURL = url => { blobs.delete(String(url)); revoke(url); };
  window.fetch = async (input, options) => {
    if (typeof input === 'string' && blobs.has(input)) return new Response(blobs.get(input));
    if (pending.size >= 4) throw new TypeError("Too many private requests");
    const request = new Request(input, options);
    let body = null;
    if (request.body !== null) {
      const bytes = new Uint8Array(await request.arrayBuffer());
      if (bytes.length > 8388608) throw new TypeError('Request too large');
      let binary = '';
      for (let i=0;i<bytes.length;i+=8192) binary+=String.fromCharCode(...bytes.subarray(i,i+8192));
      body=btoa(binary);
    }
    const id = ++sequence;
    return new Promise((resolve,reject)=>{
      if (pending.size >= 4) throw new TypeError("Too many private requests");
      const raw = JSON.stringify({id,url:request.url,method:request.method,headers:Object.fromEntries(request.headers),body});
      if (raw.length > 12000000) throw new TypeError("Request too large");
      const timer = setTimeout(()=>{
        pending.delete(id);
        reject(new TypeError("Private request timed out"));
      }, 35000);
      pending.set(id,{resolve,reject,timer,head:request.method==='HEAD'});
      try { bridge.postMessage(raw); }
      catch(e) { clearTimeout(timer); pending.delete(id); reject(e); }
    });
  };
})();
"""

// Shared across tabs. Never queue a coroutine retaining an untrusted message.
private val slots = java.util.concurrent.Semaphore(4)
private val requestPrefix = Regex("""^\s*\{\s*"id"\s*:\s*([0-9]{1,10})\s*[,}]""")

internal fun bridgeId(raw: String) =
    requestPrefix.find(raw.take(64))?.groupValues?.get(1)?.toIntOrNull() ?: 0

internal fun BrowserModel.attachFetch(tab: BrowserTab, scope: CoroutineScope) {
    val site = requireNotNull(tab.site)
    val origin = "https://${site.manifest.alias}"
    val rules = setOf(origin)
    WebViewCompat.addDocumentStartJavaScript(tab.webView,FETCH,rules)
    WebViewCompat.addWebMessageListener(tab.webView,"privateHTTPS",rules) { _, message, source, main, reply ->
        val document = tab.documentId
        fun current() = !locked && presented && selected === tab && tab.origin == origin &&
            tab.documentId == document && site in installations
        if (!main || source.toString().trimEnd('/') != origin) return@addWebMessageListener
        val raw = runCatching { message.data }.getOrNull().orEmpty()
        // The bridge always writes the numeric ID first, even on oversized messages.
        val id = bridgeId(raw)
        val denied = """{"id":$id,"error":"denied"}"""
        fun respond(text: String) {
            if (tab.documentId == document && tab in tabs) runCatching { reply.postMessage(text) }
        }
        if (id <= 0 || raw.length > 12_000_000 || !current() || !slots.tryAcquire()) {
            respond(denied)
            return@addWebMessageListener
        }
        scope.launch {
            val text = try {
                withContext(Dispatchers.IO) {
                    val request = Json.decodeFromString<SiteRequest>(raw)
                    require(request.id == id)
                    Json.encodeToString(siteTransport(site.manifest,request,::current))
                }
            } catch (_: Exception) { denied }
            respond(if (current()) text else denied)
        }.invokeOnCompletion { slots.release() }
    }
}
