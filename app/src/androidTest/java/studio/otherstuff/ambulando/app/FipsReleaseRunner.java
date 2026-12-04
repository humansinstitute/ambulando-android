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
    private final String peer = "npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d";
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
            if (mode.equals("internet")) internetJourney();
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
