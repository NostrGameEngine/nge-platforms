package org.ngengine.platform.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.Test;
import org.ngengine.platform.AsyncTask;

public class AndroidAsyncTaskTest {

    @Test
    public void observesCloseBeforeAndAfterCompletionWithoutScheduling() {
        AndroidThreadedPlatform platform = new AndroidThreadedPlatform(null);
        AtomicReference<Consumer<Void>> finish = new AtomicReference<>();
        AsyncTask<Void> task = platform.wrapPromise((resolve, reject) -> finish.set(resolve));
        List<Object> results = new ArrayList<>();
        task.observeCompletion(value -> results.add("closed"), results::add);
        assertTrue(results.isEmpty());

        finish.get().accept(null);
        assertEquals(List.of("closed"), results);
        task.observeCompletion(value -> results.add("already closed"), results::add);
        task.cancel();
        assertEquals(List.of("closed", "already closed"), results);
        assertTrue(task.isSuccess());
    }

    @Test
    public void observesOriginalFailureAndCancellationExactlyOnce() {
        AndroidThreadedPlatform platform = new AndroidThreadedPlatform(null);
        Exception cause = new IllegalStateException("Close failed");
        AsyncTask<Void> failed = platform.wrapPromise((resolve, reject) -> reject.accept(new CompletionException(cause)));
        List<Throwable> errors = new ArrayList<>();
        failed.observeCompletion(value -> fail("Unexpected success"), errors::add);
        assertSame(cause, errors.get(0));
        AsyncTask<Void> pending = platform.wrapPromise((resolve, reject) -> {});
        pending.observeCompletion(value -> fail("Unexpected success"), errors::add);
        pending.cancel();
        pending.cancel();
        assertEquals(2, errors.size());
        assertTrue(errors.get(1) instanceof CancellationException);
    }
}
