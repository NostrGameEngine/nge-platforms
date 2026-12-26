package org.ngengine.platform;

import static org.junit.Assert.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class TestDebugCode {
    private static final boolean INITIAL = Boolean.parseBoolean(System.getProperty("nge-platforms.debugCode", "true"));

    @Test
    public void diagnosticsFollowAssertions() {
        var calls = new AtomicInteger();
        assertTrue(NGEUtils.dbg(calls::incrementAndGet));
        assertEquals(INITIAL && NGEUtils.class.desiredAssertionStatus() ? 1 : 0, calls.get());
    }

    @Test
    public void assertionWrappedDiagnosticsFollowCallerAssertions() {
        var calls = new AtomicInteger();
        assert NGEUtils.dbg(calls::incrementAndGet);
        assertEquals(
            INITIAL && TestDebugCode.class.desiredAssertionStatus() && NGEUtils.class.desiredAssertionStatus() ? 1 : 0,
            calls.get()
        );
    }

    @Test
    public void diagnosticsCanBeDisabledWithoutDisablingOrdinaryAssertions() {
        var calls = new AtomicInteger();
        try {
            NGEUtils.setDebugCodeEnabled(false);
            assertTrue(NGEUtils.dbg(calls::incrementAndGet));
            assertEquals(0, calls.get());
            if (TestDebugCode.class.desiredAssertionStatus()) {
                assertThrows(AssertionError.class, () -> { assert false : "Ordinary assertion remains enabled"; });
            }
            NGEUtils.setDebugCodeEnabled(true);
            assertTrue(NGEUtils.dbg(calls::incrementAndGet));
            assertEquals(NGEUtils.class.desiredAssertionStatus() ? 1 : 0, calls.get());
        } finally {
            NGEUtils.setDebugCodeEnabled(INITIAL);
        }
    }
}
