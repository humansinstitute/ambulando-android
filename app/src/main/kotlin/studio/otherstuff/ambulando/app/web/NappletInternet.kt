package studio.otherstuff.ambulando.app.web

import android.content.SharedPreferences
import android.webkit.WebView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import studio.otherstuff.ambulando.core.browser.NappletNetwork
import java.util.concurrent.Semaphore

private val slots = Semaphore(4)

internal const val INTERNET_SCRIPT = """
for(const name of ['RTCPeerConnection','webkitRTCPeerConnection','WebTransport']){
    Object.defineProperty(window,name,{value:undefined});
}
const bridge=window.nappletInternet, pending=new Map();
let sequence=0;
bridge.onmessage=event=>{
    const r=JSON.parse(event.data), call=pending.get(r.id);
    if(!call)return;
    pending.delete(r.id);
    clearTimeout(call.timer);
    if(!r.status)return call.reject(new TypeError(r.denied?'Internet access denied':'Network request failed'));
    try {
        const body=[204,205].includes(r.status)?null:Uint8Array.from(atob(r.body),c=>c.charCodeAt(0));
        call.resolve(new Response(body,{status:r.status}));
    } catch(e){call.reject(e)}
};
window.runtime=window.runtime||{};
window.runtime.network={fetch:async function(url,options){
    if(options!==undefined && (!options || typeof options!=='object' || Array.isArray(options) ||
        Object.keys(options).some(k=>k!=='method') ||
        (options.method!==undefined && String(options.method).toUpperCase()!=='GET')))
        throw new TypeError('Only GET is supported');
    if(arguments.length>2||typeof url!=='string'||url.length>4096||pending.size>=4)
        throw new TypeError('Expected one HTTPS URL or too many requests');
    const id=++sequence;
    return new Promise((resolve,reject)=>{
        const timer=setTimeout(()=>{pending.delete(id);reject(new TypeError('Internet request timed out'))},120000);
        pending.set(id,{resolve,reject,timer});
        bridge.postMessage(window.nappletSession+'|'+id+'|'+url);
    });
}};
"""

class NappletInternet(
    private val preferences: SharedPreferences,
    private val key: String,
    private val current: () -> Boolean
) {
    private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var prompt by mutableStateOf<CompletableDeferred<Boolean>?>(null)
    @Volatile private var generation = 0L
    private fun allowed() = NappletNetwork.decision(preferences.getLong(key, 0))

    fun interrupt() {
        generation++
        calls.forEach { it.cancel() }
        prompt?.complete(false)
        prompt = null
    }

    fun close() {
        interrupt()
        scope.cancel()
    }

    fun review(): Deferred<Boolean> {
        return prompt ?: CompletableDeferred<Boolean>().also { choice ->
            prompt = choice
            scope.launch {
                if (withTimeoutOrNull(85_000) { choice.await() } == null && prompt === choice) interrupt()
            }
        }
    }

    @Composable fun Dialog(name: String) {
        val decision = prompt ?: return
        val choices = listOf("Yes forever", "Yes 1 day", "Yes 7 days", "No")
        val until = remember(decision) { preferences.getLong(key, 0) }
        val existing = when (until) {
            0L -> "No choice saved"
            NappletNetwork.DENIED -> "No"
            Long.MAX_VALUE -> "Yes forever"
            else -> (if (allowed() == true) "Allowed until " else "Expired ") +
                java.text.DateFormat.getDateTimeInstance().format(java.util.Date(until))
        }
        var selected by remember(decision) {
            mutableIntStateOf(when (until) {
                0L, Long.MAX_VALUE -> 0
                NappletNetwork.DENIED -> 3
                else -> if (until - System.currentTimeMillis() > NappletNetwork.DAY) 2 else 1
            })
        }
        fun finish(save: Boolean) {
            if (decision !== prompt) return
            if (save && current()) {
                val now = System.currentTimeMillis()
                val until = when (selected) {
                    0 -> Long.MAX_VALUE
                    1 -> now + NappletNetwork.DAY
                    2 -> now + 7 * NappletNetwork.DAY
                    else -> NappletNetwork.DENIED
                }
                val preferencesBeforeChange = preferences.getLong(key, 0)
                preferences.edit().putLong(key, until).apply()
                if (until == NappletNetwork.DENIED || until < preferencesBeforeChange) {
                    generation++
                    calls.forEach { it.cancel() }
                }
            }
            decision.complete(save && current() && allowed() == true)
            prompt = null
        }
        AlertDialog(onDismissRequest = { finish(false) },
            title = { Text("Can access internet?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("$name can contact public HTTPS sites and share data through the URLs it requests.")
                    Text("Current choice · $existing")
                    choices.forEachIndexed { index, label ->
                        Row(Modifier.fillMaxWidth().selectable(selected == index, role = Role.RadioButton,
                            onClick = { selected = index }).minimumInteractiveComponentSize(),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected == index, onClick = null)
                            Text(label)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { finish(true) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { finish(false) }) { Text("Cancel") } })
    }

    internal fun attach(view: WebView, session: String) {
        WebViewCompat.addWebMessageListener(view, "nappletInternet", setOf("*")) { _, message, origin, main, reply ->
            if (!main || origin.toString() !in setOf("null", "")) return@addWebMessageListener
            val raw = runCatching { message.data }.getOrNull() ?: return@addWebMessageListener
            if (raw.length > 4200 || !raw.startsWith("$session|")) return@addWebMessageListener
            val parts = raw.split('|', limit = 3)
            val id = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return@addWebMessageListener
            val failed = """{"id":$id}"""
            val denied = """{"id":$id,"denied":true}"""
            fun respond(value: String) { runCatching { reply.postMessage(value) } }
            if (!current() || parts.size != 3 || !slots.tryAcquire()) {
                respond(failed)
                return@addWebMessageListener
            }
            val start = generation
            fun active() = generation == start && scope.isActive && current() && allowed() == true
            scope.launch {
                var call: okhttp3.Call? = null
                val result = try {
                    NappletNetwork.request(parts[2])
                    if (!(allowed() ?: review().await())) denied
                    else withContext(Dispatchers.IO) {
                        Json.encodeToString(NappletNetwork.get(id, parts[2], { request ->
                            call = request
                            calls.add(request)
                            NappletNetwork.limitToGrant(request, preferences.getLong(key, 0))
                            if (!active()) request.cancel()
                        }, ::active))
                    }
                } catch (_: Exception) { failed }
                finally { call?.let { calls.remove(it) } }
                if (scope.isActive) respond(if (result == denied || active()) result else failed)
            }.invokeOnCompletion { slots.release() }
        }
    }
}
