/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package org.ngengine.platform.jvm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;

public class PlatformExecutorTest {
    private final JVMAsyncPlatform platform = new JVMAsyncPlatform();

    @After
    public void closePlatform() {
        platform.shutdown();
    }

    @Test
    public void defaultWorkReusesComputeWorkersAndBlockingTasksUseVirtualThreads() throws Exception {
        assertSame(platform.getExecutor(), platform.getExecutor(true, -1, -1));
        assertSame(platform.getExecutor(2), platform.getExecutor(true, 2, 2));
        FutureTask<Boolean> blocking = new FutureTask<>(() -> Thread.currentThread().isVirtual());
        platform.getExecutor(false).execute(blocking);
        assertTrue(blocking.get(5, TimeUnit.SECONDS));

        Object hint = new StringBuilder("navigation");
        Executor named = platform.getExecutor(hint, 1);
        FutureTask<Thread> first = new FutureTask<>(() -> {
            assertEquals("navigation", Thread.currentThread().getName());
            return Thread.currentThread();
        });
        named.execute(first);
        Thread worker = first.get(5, TimeUnit.SECONDS);
        assertFalse(worker.isVirtual());
        assertNotSame(Thread.currentThread(), worker);
        FutureTask<String> second = new FutureTask<>(() -> {
            assertSame(worker, Thread.currentThread());
            return Thread.currentThread().getName();
        });
        platform.getExecutor(1, 1).execute(second);
        assertNotEquals("navigation", second.get(5, TimeUnit.SECONDS));

        FutureTask<String> third = new FutureTask<>(() -> Thread.currentThread().getName());
        platform.getExecutor(getClass(), false).execute(third);
        assertEquals(getClass().toString(), third.get(5, TimeUnit.SECONDS));
    }

    @Test
    public void elasticWorkersGrowUnderLoadAndQueueBeyondMaximum() throws Exception {
        Executor executor = platform.getExecutor("path", true, 1, 2);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch both = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch third = new CountDownLatch(1);
        Runnable wait = () -> {
            first.countDown();
            both.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            executor.execute(wait);
            assertTrue(first.await(5, TimeUnit.SECONDS));
            executor.execute(wait);
            assertTrue(both.await(5, TimeUnit.SECONDS));
            platform.getExecutor(1, 2).execute(third::countDown);
            assertFalse(third.await(100, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(third.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void boundsCanBeAutomaticButNotZeroOrReversed() {
        assertNotNull(platform.getExecutor("cpu", -1, 1));
        assertNotNull(platform.getExecutor(false, 3, -1));
        assertThrows(IllegalArgumentException.class, () -> platform.getExecutor(0));
        assertThrows(IllegalArgumentException.class, () -> platform.getExecutor(false, -2));
        assertThrows(IllegalArgumentException.class, () -> platform.getExecutor(null, false, 4, 3));
    }
}
