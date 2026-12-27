package studio.otherstuff.ambulando.app.web;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Reopening a file queues its first read behind any previously accepted save. */
final class QuickDataQueue {
    private static final Map<String, QuickDataQueue> active = new HashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private int pending;

    static Executor forFile(String workspace, String file) {
        String key = workspace + "/" + file;
        return task -> {
            synchronized (active) {
                QuickDataQueue queue = active.computeIfAbsent(key, ignored -> new QuickDataQueue());
                queue.pending++;
                queue.worker.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        synchronized (active) {
                            if (--queue.pending == 0) {
                                active.remove(key);
                                queue.worker.shutdown();
                            }
                        }
                    }
                });
            }
        };
    }
}
