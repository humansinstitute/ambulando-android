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
      pending.set(id,{resolve,reject,head:request.method==='HEAD'});
      bridge.postMessage(JSON.stringify({id,url:request.url,method:request.method,headers:Object.fromEntries(request.headers),body}));
    });
  };
})();
"""

internal fun BrowserModel.attachFetch(tab: BrowserTab, scope: CoroutineScope) {
    val site = requireNotNull(tab.site)
    val origin = "https://${site.manifest.alias}"
    val rules = setOf(origin)
    WebViewCompat.addDocumentStartJavaScript(tab.webView,FETCH,rules)
    WebViewCompat.addWebMessageListener(tab.webView,"privateHTTPS",rules) { _, message, source, main, reply ->
        val document = tab.documentId
        fun current() = !locked && presented && selected === tab && tab.origin == origin &&
            tab.documentId == document && site in installations
        if (!main || source.toString().trimEnd('/') != origin || !current()) return@addWebMessageListener
        val raw = message.data ?: return@addWebMessageListener
        if (raw.length > 12000000) return@addWebMessageListener
        scope.launch {
            var id = 0
            val text = try {
                withContext(Dispatchers.IO) {
                    val request = Json.decodeFromString<SiteRequest>(raw)
                    id = request.id
                    Json.encodeToString(siteTransport(site.manifest,request,::current))
                }
            } catch (_: Exception) { """{"id":$id}""" }
            if (tab.documentId == document && tab in tabs) runCatching { reply.postMessage(text) }
        }
    }
}
