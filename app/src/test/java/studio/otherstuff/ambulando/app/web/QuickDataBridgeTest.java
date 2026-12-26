package studio.otherstuff.ambulando.app.web;

import org.json.JSONObject;
import org.junit.Test;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner.class)
public class QuickDataBridgeTest {
    @Test public void closeInvalidatesOnce() {
        List<String> events = new ArrayList<>();
        QuickDataPort port = new QuickDataPort(null, Runnable::run, () -> events.add("closed"), "", "");
        port.close();
        port.close();
        port.connect(null);
        assertEquals(1, events.size());
    }
    @Test public void rejectScopeOverrideForeignAndStaleWrites() throws Exception {
        List<String> calls = new ArrayList<>();
        QuickDataBridge.Store store = (QuickDataBridge.Store)Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class[]{QuickDataBridge.Store.class}, (p, m, args) -> {
                calls.add(m.getName());
                return new JSONObject().put("id","x").put("version",2).put("createdBy","alice");
            });
        QuickDataBridge alice = new QuickDataBridge(store,"alice");
        QuickDataBridge bob = new QuickDataBridge(store,"bob");
        JSONObject req = new JSONObject().put("seq",3).put("op","delete")
            .put("collection","responses").put("id","x").put("version",2);
        req.put("fileId","other");
        assertTrue(alice.handle(req.toString()).contains("error"));
        assertTrue(calls.isEmpty());
        req.remove("fileId");
        assertTrue(bob.handle(req.toString()).contains("error"));
        assertTrue(alice.handle(req.put("version",1).toString()).contains("conflict"));
        assertFalse(calls.contains("changeOwn"));
        assertTrue(alice.handle(req.put("version",2).toString()).contains("result"));
        assertTrue(calls.contains("changeOwn"));
    }
}
