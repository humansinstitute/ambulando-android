package studio.otherstuff.ambulando.app.web;

import org.junit.Test;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class QuickDataQueueTest {
    @Test public void reopenedReadWaitsForSaveAndLeaseRelease() throws Exception {
        Executor first = QuickDataQueue.forFile("w", "f");
        AtomicReference<String> state = new AtomicReference<>("empty");
        CountDownLatch release = new CountDownLatch(1);
        first.execute(() -> {
            try {
                if (release.await(5, TimeUnit.SECONDS)) state.set("written");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        first.execute(() -> state.compareAndSet("written", "closed"));
        FutureTask<String> read = new FutureTask<>(state::get);
        QuickDataQueue.forFile("w", "f").execute(read);
        try {
            FutureTask<String> other = new FutureTask<>(state::get);
            QuickDataQueue.forFile("other", "f").execute(other);
            assertEquals("empty", other.get(2, TimeUnit.SECONDS));
            assertFalse(read.isDone());
        } finally {
            release.countDown();
        }
        assertEquals("closed", read.get(2, TimeUnit.SECONDS));
    }
}
