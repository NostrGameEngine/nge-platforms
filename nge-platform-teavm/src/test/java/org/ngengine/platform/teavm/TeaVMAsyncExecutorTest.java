package org.ngengine.platform.teavm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.Executor;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.teavm.junit.JsModuleTest;
import org.teavm.junit.ServeJS;
import org.teavm.junit.SkipJVM;
import org.teavm.junit.AsyncEnabled;
import org.teavm.junit.TeaVMTestRunner;

@RunWith(TeaVMTestRunner.class)
@AsyncEnabled
@JsModuleTest
@SkipJVM
public class TeaVMAsyncExecutorTest {
    @Test
    @ServeJS(from = "org/ngengine/platform/teavm/TeaVMBinds.bundle.js", as = "org/ngengine/platform/teavm/TeaVMBinds.bundle.js")
    public void namedExecutorQueuesWhileTheOnlyWorkerIsSuspended() throws Exception {
        TeaVMPlatform platform = new TeaVMPlatform();
        Executor first = platform.getExecutor("generation", 1);
        Executor second = platform.getExecutor("planning", true, 1, 1);
        StringBuilder order = new StringBuilder();
        boolean[] managed = new boolean[2];
        first.execute(() -> {
            managed[0] = TeaVMAsyncExecutor.isWorkerThread();
            order.append(Thread.currentThread().getName());
            TeaVMBinds.delayPromise(10).await();
            managed[1] = TeaVMAsyncExecutor.isWorkerThread();
            order.append("-done");
        });
        second.execute(() -> order.append("/").append(Thread.currentThread().getName()));
        assertTrue(order.length() == 0);
        for (int i = 0; i < 100 && order.indexOf("/") == -1; i++) {
            Thread.sleep(10);
        }
        assertEquals("generation-done/planning", order.toString());
        assertTrue(managed[0] && managed[1]);
        assertFalse(TeaVMAsyncExecutor.isWorkerThread());
    }

    @Test
    @ServeJS(from = "org/ngengine/platform/teavm/TeaVMBinds.bundle.js", as = "org/ngengine/platform/teavm/TeaVMBinds.bundle.js")
    public void backgroundWorkersDoNotInheritInputPriorityIncludingWhenReused() throws Exception {
        TeaVMPlatform platform = new TeaVMPlatform();
        TeaVMAsyncExecutor executor = new TeaVMAsyncExecutor(platform);
        try {
            int[] priority = new int[3];
            Throwable[] failure = {null};
            Thread input = new Thread(() -> {
                try {
                    for (int i = 0; i < priority.length; i++) {
                        priority[i] = executor.run(() -> Thread.currentThread().getPriority()).await();
                    }
                } catch (Throwable error) {
                    failure[0] = error;
                }
            }, "test input");
            input.setPriority(Thread.MAX_PRIORITY);
            input.start();
            input.join();
            if (failure[0] != null) throw new AssertionError(failure[0]);
            for (int actual : priority) assertEquals(Thread.NORM_PRIORITY, actual);
        } finally {
            executor.close();
        }
    }
}
