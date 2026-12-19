package studio.otherstuff.ambulando.app.web

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.core.surfaces.*
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class NappletRuntimeWebHostTest {
    @Test fun arbitraryBundleReplayDirtyBusyAndOpaqueSandbox() {
        val i=InstrumentationRegistry.getInstrumentation()
        val id="unknown-"+java.util.UUID.randomUUID().toString()
        val name="binding_"+java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val manifest=buildJsonObject { put("version",3); put("napplet_id",id); put("bundle_version","1.0.0"); put("title","Unknown"); put("icon","🌱"); put("runtime",buildJsonObject {put("protocol",3);put("min_host",3)});put("collections",buildJsonObject {put(name,buildJsonObject {put("scope","personal");put("schema_version",1);put("operations",buildJsonArray {add("get");add("create")})})});put("capabilities",JsonObject(emptyMap())) }
        val declaration="<script type=\"application/json\" id=\"wingman-napplet-manifest\">$manifest</script>"
        val accepted=CopyOnWriteArrayList<String>(); var first=true
        lateinit var host: NappletRuntimeWebHost
        i.runOnMainSync { host=NappletRuntimeWebHost.create(i.targetContext,declaration+"""<script>
            const base={type:'wingman-napplet-data',version:3,session:nappletSession,requestId:'busy',operation:'get',collection:'$name',record_id:'note'};
            parent.postMessage(base,'*');parent.postMessage(base,'*');parent.postMessage(base,'*');
            parent.postMessage({...base,requestId:'dirty',operation:'dirty',dirty:true,collection:undefined},'*');
            parent.postMessage({type:base.type,version:3,session:nappletSession,requestId:'dirty',operation:'dirty',dirty:true},'*');
            parent.postMessage({type:base.type,version:3,session:nappletSession,requestId:'dirty',operation:'dirty',dirty:false},'*');
            parent.postMessage({...base,requestId:'extra',fileId:'11111111-1111-4111-8111-111111111111'},'*');
            parent.postMessage({...base,requestId:'wrong',session:'wrong'},'*');
            let serial=0;const save=value=>parent.postMessage({...base,requestId:'invalid'+(++serial),operation:'create',base_revision:0,value},'*');
            save({sparse:[,]});const huge=[];huge.length=4294967295;save({huge});
            save({date:new Date(0)});save({map:new Map([['a',1]])});save({minus:-0});save({number:NaN});save({number:Infinity});
            const extended=[0];extended.extra=true;save({extended});save(JSON.parse('{"constructor":0}'));save({text:'\ud800'});save({text:'a'.repeat(65537)});
            let deep={};for(let n=0;n<33;n++)deep={next:deep};save(deep);save({nodes:Array(49999).fill(null)});
            const large={};for(let n=0;n<17;n++)large['k'+n]='a'.repeat(65536);save(large);
            parent.postMessage({...base,requestId:'valid',operation:'create',base_revision:0,value:{zero:0,answered:false}},'*');
            addEventListener('message',e=>{if(e.source===parent&&e.data.status==='ready') document.title='reply|'+e.data.result.record.data.zero+'|'+e.data.result.record.data.answered});
            if(typeof window.nostr!=='undefined') document.title='breach';
        </script>""",manifest,accept={ request ->
            if(first) { first=false; false } else { accepted+=NappletRuntimeProtocol.text(request,"requestId"); true }
        },onStopped={}).getOrThrow() }
        val deadline=System.currentTimeMillis()+15000
        while(System.currentTimeMillis()<deadline && accepted.size<3) Thread.sleep(50)
        assertEquals(listOf("busy","dirty","valid"),accepted.toList())
        assertTrue(host.session.matches(Regex("[a-f0-9]{32}")))
        i.runOnMainSync { assertNotEquals("breach",host.view.title); host.deliver(NappletRuntimeProtocol.result(host.session,"valid",buildJsonObject { put("record",buildJsonObject {put("data",buildJsonObject {put("zero",0);put("answered",false)})}) })) }
        var title=""
        while(System.currentTimeMillis()<deadline && title!="reply|0|false") { i.runOnMainSync { title=host.view.title.orEmpty() }; Thread.sleep(50) }
        assertEquals("reply|0|false",title)
        i.runOnMainSync { assertFalse(host.view.settings.domStorageEnabled); assertTrue(host.view.settings.blockNetworkLoads); assertFalse(host.view.settings.allowFileAccess); host.destroy() }
    }

    @Test fun internetDecisionsSurviveRemountAndStayIsolated() {
        val i = InstrumentationRegistry.getInstrumentation()
        val prefs = i.targetContext.getSharedPreferences("test-network", 0)
        prefs.edit().clear().putLong("one", Long.MAX_VALUE).putLong("two", -1).commit()
        fun checkPage(key: String, script: String, expected: String) {
            lateinit var host: NappletRuntimeWebHost
            i.runOnMainSync {
                val access = NappletInternet(prefs, key) { true }
                host = NappletRuntimeWebHost.create(i.targetContext, """<script>
                    const get=window.runtime.network.fetch;
                    (async()=>{ $script })().then(v=>document.title='result:'+v,
                        e=>document.title='result:denied');
                    </script>""", JsonObject(emptyMap()), access, { false }, {}).getOrThrow()
            }
            try {
                val deadline = System.currentTimeMillis()+45000
                var title = ""
                while (!title.startsWith("result:") && System.currentTimeMillis()<deadline) {
                    i.runOnMainSync { title=host.view.title.orEmpty() }
                    Thread.sleep(100)
                }
                assertEquals("result:$expected", title)
            } finally { i.runOnMainSync { host.destroy() } }
        }
        checkPage("two", "try { await get('https://example.com') } catch(e) { return e.message }", "Internet access denied")
        checkPage("one", "return await get('https://127.0.0.1')", "denied")
        checkPage("one", "return await get('https://example.com',{method:'POST'})", "denied")
        checkPage("one", "return await get('http://example.com')", "denied")
        if (InstrumentationRegistry.getArguments().getString("live") == "yes") {
            val live = """
                try { await get('https://invalid.invalid'); return false }
                catch (e) { if (/denied|permission/i.test(e.message)) return false }
                const url='https://api.coinbase.com/v2/prices/BTC-USD/spot';
                const [a,b]=await Promise.all([get(url),get(url,{method:'GET'})]);
                return a instanceof Response && a.ok && b.status===200 &&
                    Number((await a.json()).data.amount)>0 && JSON.parse(await b.text()).data.base==='BTC';
            """
            repeat(2) { checkPage("one", live, "true") }
        }
    }

    /** Optional local bundle fixture, never packaged in the app. */
    @Test fun installedBundleStatus() {
        val expected = InstrumentationRegistry.getArguments().getString("expectedStatus") ?: return
        val i = InstrumentationRegistry.getInstrumentation()
        val html = i.targetContext.openFileInput("fixture.html").bufferedReader().use { it.readText() }
        val prefs = i.targetContext.getSharedPreferences("fixture-network", 0)
        prefs.edit().putLong("test", Long.MAX_VALUE).commit()
        lateinit var host: NappletRuntimeWebHost
        i.runOnMainSync {
            host = NappletRuntimeWebHost.create(i.targetContext, html, JsonObject(emptyMap()),
                NappletInternet(prefs, "test") { true }, { false }, {}).getOrThrow()
        }
        val status = java.util.concurrent.atomic.AtomicReference("")
        try {
            val deadline = System.currentTimeMillis()+45000
            while (!status.get().contains(expected) && System.currentTimeMillis()<deadline) {
                i.runOnMainSync {
                    host.view.evaluateJavascript("document.getElementById('status')?.textContent") { status.set(it) }
                }
                Thread.sleep(250)
            }
            assertTrue(status.get(), status.get().contains(expected))
        } finally { i.runOnMainSync { host.destroy() } }
    }
}
