package studio.otherstuff.ambulando.app.web;

import android.net.Uri;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebView;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/** Single use. Created by the file host only after binding the store to an authorised file.
 * Pass an ordered background executor and the two bundled scripts loaded off the UI thread.
 * Close detaches replies immediately. Accepted work retains live access checks. */
public final class QuickDataPort implements AutoCloseable {
    private final QuickDataBridge bridge;
    private final Executor worker;
    private final Runnable invalidate;
    private final String script;
    private final AtomicInteger pending = new AtomicInteger();
    private volatile boolean closed;
    private WebMessagePort port;

    QuickDataPort(QuickDataBridge bridge, Executor worker, Runnable invalidate,
                  String bootstrap, String library) {
        this.bridge = bridge;
        this.worker = worker;
        this.invalidate = invalidate;
        script = "<script>" + bootstrap + "(" + library + ")</script>";
    }

    String script() { return script; }

    void connect(WebView view) {
        if (closed || port != null) return;
        WebMessagePort[] pair = view.createWebMessageChannel();
        port = pair[0];
        port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort source, WebMessage message) {
                if (closed || message.getData() == null || message.getData().length() > 65536
                        || pending.get() >= 32) return;
                pending.incrementAndGet();
                try {
                    worker.execute(() -> {
                        try {
                            String reply = bridge.handle(message.getData());
                            if (closed) return;
                            new android.os.Handler(view.getWebViewLooper()).post(() -> {
                                if (!closed) source.postMessage(new WebMessage(reply));
                            });
                        } finally {
                            pending.decrementAndGet();
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    pending.decrementAndGet();
                }
            }
        });
        // The isolated document has an opaque origin. Never reuse the view for another load.
        view.postWebMessage(new WebMessage("amb.quickData", new WebMessagePort[]{pair[1]}), Uri.EMPTY);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        worker.execute(invalidate);
        if (port != null) port.close();
    }
}
