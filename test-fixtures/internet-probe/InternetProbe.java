package studio.otherstuff.fipsinternetprobe;

/** Separate UID: ordinary DNS/HTTPS must remain usable while Ambulando owns a VPN. */
public final class InternetProbe extends android.app.Activity {
    @Override public void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        final String stage = getIntent().getStringExtra("stage");
        new Thread(() -> {
            String result;
            long start = System.currentTimeMillis();
            try {
                java.net.InetAddress.getAllByName("example.com");
                javax.net.ssl.HttpsURLConnection connection = (javax.net.ssl.HttpsURLConnection)
                        new java.net.URL("https://example.com/").openConnection();
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(8000);
                try {
                    if (connection.getResponseCode() != 200) {
                        throw new Exception("HTTP " + connection.getResponseCode());
                    }
                } finally {
                    connection.disconnect();
                }
                result = "PASS";
            } catch (Exception failure) {
                result = "FAIL " + failure;
            }
            android.util.Log.i("SeparateInternetProbe",
                    stage + " " + result + " " + (System.currentTimeMillis() - start) + "ms");
            runOnUiThread(this::finish);
        }).start();
    }
}
