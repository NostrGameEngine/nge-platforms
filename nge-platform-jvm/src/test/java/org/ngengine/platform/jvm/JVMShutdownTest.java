package org.ngengine.platform.jvm;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class JVMShutdownTest {
    @Test
    public void cleanupRunsOnceInOrderWhileTransportsAreAvailable() {
        var platform = new JVMAsyncPlatform();
        var client = platform.getWebsocketHttpClient();
        var calls = new ArrayList<String>();
        Runnable same = () -> calls.add("registered twice");
        Runnable remove = platform.registerBeforeShutdown(same);
        platform.registerBeforeShutdown(() -> {
            calls.add(client.isTerminated() || platform.executor.isShutdown() ? "closed" : "open");
            throw new IllegalStateException("Simulated cleanup failure");
        });
        platform.registerBeforeShutdown(same);
        remove.run();
        remove.run();
        platform.shutdown();
        platform.shutdown();
        assertEquals(List.of("open", "registered twice"), calls);
        assertTrue(platform.executor.isShutdown());
        assertThrows(IllegalStateException.class, () -> platform.registerBeforeShutdown(same));
    }

    @Test(timeout = 10000)
    public void sharedPoolsRemainAvailableForCleanupAndRejectNewWorkAfterShutdown() throws Exception {
        var platform = new JVMAsyncPlatform();
        var pool = platform.getExecutor("cleanup", 1);
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cleanupRan = new AtomicBoolean();
        try {
            pool.execute(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    stopped.countDown();
                }
            });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            platform.registerBeforeShutdown(() -> {
                pool.execute(() -> {});
                cleanupRan.set(true);
            });
            platform.shutdown();
            assertTrue(cleanupRan.get());
            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {}));
            assertThrows(RejectedExecutionException.class, () -> platform.getExecutor(false, 2).execute(() -> {}));
            assertTrue(stopped.await(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            platform.shutdown();
        }
    }

    @Test(timeout = 10000)
    public void stuckCallbackCannotHoldUpExecutorShutdownOrRunLaterCallbacks() throws Exception {
        var platform = new JVMAsyncPlatform();
        var release = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var late = new AtomicBoolean();
        platform.registerBeforeShutdown(() -> {
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    interrupted.countDown();
                }
            }
            finished.countDown();
        });
        platform.registerBeforeShutdown(() -> late.set(true));
        try {
            platform.shutdown();
            assertTrue(platform.executor.isShutdown());
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        assertFalse(late.get());
    }
}
