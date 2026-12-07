package studio.otherstuff.ambulando.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.FileInputStream;
import java.net.InetAddress;
import java.net.URL;
import java.security.MessageDigest;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;
import studio.otherstuff.ambulando.app.fips.bundled.*;

/** No AndroidX/JUnit/Kotlin test-runtime linkage: exercises the exact optimized target APK. */
public final class FipsReleaseRunner extends Instrumentation {
    private Bundle arguments;
    private final StringBuilder evidence = new StringBuilder();
    private Context target;
    private Activity main;
    private String peer = "npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d";
    @Override public void onCreate(Bundle args) { arguments = args; super.onCreate(args); start(); }
    private void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private void record(String message) { evidence.append(message).append('\n'); android.util.Log.i("FipsReleaseProbe", message); }
    @Override public void onStart() {
        target = getTargetContext();
        Bundle result = new Bundle();
        try {
            String certificate = certificate();
            require(certificate.equals(arguments.getString("expectedCertificate")), "Unexpected target certificate");
            record("certificate=" + certificate);
            main = startActivitySync(target.getPackageManager().getLaunchIntentForPackage(target.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            String mode = arguments.getString("mode", "internet");
            if (mode.equals("mesh")) meshJourney();
            else if (mode.equals("internet")) internetJourney();
            else if (mode.equals("remember") || mode.equals("revoke")) permissions(mode);
            else throw new IllegalArgumentException("Unknown mode");
            record("PASS " + mode);
            result.putString("stream", evidence.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            record("FAIL " + failure);
            result.putString("stream", evidence + android.util.Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        } finally { target.stopService(new Intent(target, BundledFipsService.class)); }
    }
    private String certificate() throws Exception {
        byte[] bytes = target.getPackageManager().getPackageInfo(target.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo.getApkContentsSigners()[0].toByteArray();
        StringBuilder hex = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) hex.append(String.format("%02x", value));
        return hex.toString();
    }
    private String shell(String command) throws Exception {
        ParcelFileDescriptor descriptor = getUiAutomation().executeShellCommand(command);
        try (ParcelFileDescriptor.AutoCloseInputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096]; int count;
            while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return bytes.toString("UTF-8");
        }
    }
    private AccessibilityNodeInfo button(AccessibilityNodeInfo node, String text) {
        if (node == null) return null;
        if (node.getText() != null && text.equalsIgnoreCase(node.getText().toString())) return node;
        for (int index = 0; index < node.getChildCount(); index++) {
            AccessibilityNodeInfo found = button(node.getChild(index), text);
            if (found != null) return found;
        }
        return null;
    }
    private void click(String text) throws Exception {
        long deadline = System.currentTimeMillis() + 7000;
        while (System.currentTimeMillis() < deadline) {
            AccessibilityNodeInfo node = button(getUiAutomation().getRootInActiveWindow(), text);
            if (node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Missing button: " + text);
    }
    private void startVpn() throws Exception {
        Intent permission = VpnService.prepare(target);
        if (permission != null) { runOnMainSync(() -> main.startActivityForResult(permission, 901)); click("OK"); }
        require(VpnService.prepare(target) == null, "OS VPN permission missing");
        target.startForegroundService(new Intent(target, BundledFipsService.class));
        long deadline = System.currentTimeMillis() + 20000;
        while (FipsSharedRuntime.INSTANCE.refresh() == null && System.currentTimeMillis() < deadline) Thread.sleep(100);
        require(FipsSharedRuntime.INSTANCE.refresh() != null, "Runtime did not become ready");
    }
    private void internet(String stage) throws Exception {
        long start = System.currentTimeMillis();
        require(InetAddress.getAllByName("example.com").length > 0, stage + " DNS");
        HttpsURLConnection connection = (HttpsURLConnection) new URL("https://example.com/").openConnection();
        connection.setConnectTimeout(8000); connection.setReadTimeout(8000);
        try { require(connection.getResponseCode() == 200, stage + " HTTPS"); } finally { connection.disconnect(); }
        record(stage + " app DNS/HTTPS PASS " + (System.currentTimeMillis()-start) + "ms");
        String token = stage + "-" + android.os.SystemClock.elapsedRealtime();
        shell("am start -n studio.otherstuff.fipsinternetprobe/.InternetProbe --es stage " + token);
        long deadline = System.currentTimeMillis() + 12000; String output = "";
        while (!output.contains(token + " PASS") && !output.contains(token + " FAIL") && System.currentTimeMillis() < deadline) {
            Thread.sleep(100); output = shell("logcat -d -s SeparateInternetProbe:I *:S");
        }
        require(output.contains(token + " PASS"), stage + " separate app failed: " + output);
        record(stage + " separate app DNS/HTTPS PASS");
    }
    private void internetJourney() throws Exception {
        internet("before");
        try {
            startVpn(); internet("ready");
            ConnectivityManager manager = target.getSystemService(ConnectivityManager.class);
            for (Network network : manager.getAllNetworks()) {
                NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    require(manager.getLinkProperties(network).getDnsServers().isEmpty(), "VPN captures DNS");
                    for (android.net.RouteInfo route : manager.getLinkProperties(network).getRoutes())
                        require(route.getDestination().getPrefixLength() != 0, "VPN has default route");
                }
            }
            shell("svc wifi disable"); Thread.sleep(2000); internet("wifi-to-mobile");
            shell("svc wifi enable"); Thread.sleep(3000); internet("mobile-to-wifi");
        } finally { shell("svc wifi enable"); target.stopService(new Intent(target, BundledFipsService.class)); Thread.sleep(500); }
        internet("stopped");
    }
    private void meshJourney() throws Exception {
        peer = arguments.getString("livePeerNpub");
        require(peer != null && peer.startsWith("npub1"), "Explicit live peer required");
        String endpoint = "http://" + peer + ".fips:" + arguments.getString("livePort", "43110");
        String expectedService = arguments.getString("liveServiceNpub");
        require(expectedService != null, "Explicit expected service required");
        internet("before");
        // The separate-UID probe returns to Home; restore the foreground
        // connection screen before exercising its native consent flow.
        target.startActivity(target.getPackageManager().getLaunchIntentForPackage(target.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Thread.sleep(300);
        startVpn();
        record("native=" + FipsNative.INSTANCE.nativeInspect());
        Bundle lease = call("request", null, peer, endpoint);
        String requestId = lease.getString("requestId");
        if ("consent_required".equals(lease.getString("status"))) {
            ((PendingIntent) lease.getParcelable("consentIntent")).send();
            click("Allow once");
            long consentDeadline = System.currentTimeMillis() + 5000;
            do {
                lease = call("check", requestId, peer, endpoint);
                if ("ready".equals(lease.getString("status"))) break;
                Thread.sleep(100);
            } while (System.currentTimeMillis() < consentDeadline);
        }
        require("ready".equals(lease.getString("status")), "Exact endpoint consent missing");
        long started = System.currentTimeMillis();
        require("ok".equals(new org.json.JSONObject(FipsNative.INSTANCE.nativeConnectPeer(peer)).optString("status")), "Discovery refused");
        long budget = Math.min(60000, Math.max(30000, Long.parseLong(arguments.getString("liveObservationMs", "30000"))));
        long deadline = System.currentTimeMillis() + budget;
        long snapshotAt = System.currentTimeMillis();
        boolean connected = false;
        while (!connected && System.currentTimeMillis() < deadline) {
            if (System.currentTimeMillis() >= snapshotAt) {
                record("peerState=" + FipsNative.INSTANCE.nativePeerStatus());
                record("transportState=" + localControl("show_transports"));
                snapshotAt = System.currentTimeMillis() + 5000;
            }
            org.json.JSONArray peers = new org.json.JSONObject(FipsNative.INSTANCE.nativePeerStatus()).getJSONObject("data").getJSONArray("peers");
            for (int i=0; i<peers.length(); i++) if ("connected".equals(peers.getJSONObject(i).optString("connectivity"))) connected=true;
            if (!connected) Thread.sleep(200);
        }
        require(connected, "No authenticated peers after selected-target rendezvous");
        String ipv6 = new org.json.JSONObject(FipsNative.INSTANCE.nativeResolvePeer(peer)).getString("ipv6");
        String descriptor = meshGet(ipv6, endpoint, "/.well-known/nstack.json");
        require(expectedService.equals(new org.json.JSONObject(descriptor).getJSONObject("stack").getString("tower_npub")), "Descriptor identity mismatch");
        byte[] nonceBytes = new byte[32]; new java.security.SecureRandom().nextBytes(nonceBytes);
        StringBuilder nonce = new StringBuilder(); for (byte value : nonceBytes) nonce.append(String.format("%02x", value));
        String path = "/api/v4/installation/identity-proof?nonce=" + nonce;
        String proof = meshGet(ipv6, endpoint, path);
        org.json.JSONObject event = new org.json.JSONObject(proof).getJSONObject("proof");
        org.json.JSONObject payload = new org.json.JSONObject(event.getString("content"));
        require(nonce.toString().equals(payload.getString("nonce")), "Proof nonce mismatch");
        require((endpoint+path).equals(payload.getString("request_url")), "Proof URL mismatch");
        require(expectedService.equals(payload.getString("service_npub")), "Proof service mismatch");
        record("mesh elapsedMs=" + (System.currentTimeMillis()-started));
        record("observedAt=" + System.currentTimeMillis()/1000);
        record("publicProof=" + proof);
        internet("mesh-connected");
        call("release", requestId, peer, endpoint);
        target.stopService(new Intent(target, BundledFipsService.class)); Thread.sleep(500);
        internet("stopped");
    }
    private String localControl(String command) throws Exception {
        try (android.net.LocalSocket socket = new android.net.LocalSocket()) {
            socket.connect(new android.net.LocalSocketAddress(new java.io.File(target.getNoBackupFilesDir(), "fips/control.sock").getPath(), android.net.LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("{\"command\":\""+command+"\"}\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.UTF_8)).readLine();
        }
    }
    private String meshGet(String ipv6, String endpoint, String path) throws Exception {
        java.net.URL origin = new java.net.URL(endpoint);
        // The exact native-derived peer address routes through the app VPN.
        // Keep the canonical .fips Host; no public DNS, proxy or redirect path.
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(java.net.InetAddress.getByName(ipv6), origin.getPort()), 8000);
            socket.setSoTimeout(8000);
            String request = "GET " + path + " HTTP/1.1\r\nHost: " + origin.getAuthority() + "\r\nAccept: application/json\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[2048]; int count;
            while ((count=socket.getInputStream().read(buffer)) != -1) { bytes.write(buffer,0,count); require(bytes.size() < 65536, "Oversized proof"); }
            String reply = bytes.toString("UTF-8");
            int split = reply.indexOf("\r\n\r\n");
            require(split > 0 && reply.startsWith("HTTP/1.1 200 "), "Live mesh HTTP status");
            String headers = reply.substring(0,split).toLowerCase(java.util.Locale.ROOT);
            require(!headers.contains("transfer-encoding:"), "Unexpected streaming proof response");
            return reply.substring(split+4);
        }
    }
    private Bundle call(String method, String id, String identity, String endpoint) {
        Bundle values = new Bundle(); values.putInt("version", 1); values.putString("identityNpub", identity);
        values.putString("endpoint", endpoint); values.putString("peerNpub", peer); values.putString("purpose", "nstack");
        values.putParcelable("callback", new Messenger(new Handler(Looper.getMainLooper())));
        return target.getContentResolver().call(Uri.parse("content://"+target.getPackageName()+".fips.bundled"), method, id, values);
    }
    private void permissions(String mode) throws Exception {
        startVpn();
        String endpoint = "http://" + peer + ".fips:43110";
        FipsSharedCaller caller = new FipsSharedCaller(android.os.Process.myUid(), target.getPackageName(), certificate(), peer);
        FipsSharedEndpoint targetEndpoint = FipsSharedEndpoint.Companion.parse(endpoint, peer);
        FipsRememberedPermissions permissions = new FipsRememberedPermissions(target);
        if (mode.equals("remember")) {
            require(!permissions.allows(caller, targetEndpoint), "Fixture already remembered");
            Bundle response = call("request", null, peer, endpoint);
            require("consent_required".equals(response.getString("status")), "Expected exact endpoint consent");
            ((PendingIntent) response.getParcelable("consentIntent")).send();
            click("Always allow"); Thread.sleep(200);
            require("ready".equals(call("check", response.getString("requestId"), peer, endpoint).getString("status")), "UI result was not a real grant");
            require(permissions.allows(caller, targetEndpoint), "Permission not persisted");
        } else {
            require(permissions.allows(caller, targetEndpoint), "Prior process permission missing");
            require("ready".equals(call("request", null, peer, endpoint).getString("status")), "Remembered request not ready");
            require("consent_required".equals(call("request", null, "", endpoint).getString("status")), "Different identity inherited access");
            require("consent_required".equals(call("request", null, peer, "http://"+peer+".fips:43111").getString("status")), "Different port inherited access");
            shell("input keyevent 223"); Thread.sleep(300); require(FipsSharedRuntime.INSTANCE.refresh() == null, "Lock did not revoke live binding");
            shell("input keyevent 224"); shell("wm dismiss-keyguard"); Thread.sleep(300);
            require(FipsSharedRuntime.INSTANCE.refresh() != null, "Unlock did not allow a fresh binding");
            Bundle live = call("request", null, peer, endpoint); require("ready".equals(live.getString("status")), "Fresh lease missing");
            for (FipsRememberedPermissions.Permission permission : permissions.all())
                if (permission.matches(caller, targetEndpoint)) permissions.revoke(permission);
            FipsSharedAccess.INSTANCE.getPolicy().revokeEndpoint(caller, targetEndpoint);
            require(FipsSharedAccess.INSTANCE.getPolicy().check(live.getString("requestId"), caller) == null, "Revoke retained live grant");
            require("consent_required".equals(call("request", null, peer, endpoint).getString("status")), "Revoke retained remembered access");
        }
        record(mode + " actual provider/certificate/permission PASS");
    }
}
