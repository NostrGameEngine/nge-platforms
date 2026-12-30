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
package org.ngengine.platform.teavm;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.Test;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.ThrowableFunction;
import org.ngengine.platform.teavm.webrtc.RTCPeerConnection;
import org.ngengine.platform.transport.RTCDataChannel;
import org.ngengine.platform.transport.RTCTransport;
import org.ngengine.platform.transport.RTCTransportIceCandidate;

public class TeaVMRTCTransportUnitTest {

    private static final int STRESS_MESSAGES = 256;

    @Test
    @SuppressWarnings({ "deprecation", "rawtypes", "unchecked" })
    public void deprecatedWriteDelegatesToDefaultChannel() throws Exception {
        TeaVMRTCTransport transport = new TeaVMRTCTransport();
        setField(transport, "connId", "teavm-unit");

        RecordingChannel channel = new RecordingChannel("nostr4j-teavm-unit");
        Map map = (Map) getField(transport, "channelWrappers");
        map.put(new Object(), channel);

        byte[] payload = new byte[] { 4, 5, 6 };
        transport.write(ByteBuffer.wrap(payload)).await();

        assertEquals(1, channel.writeCount.get());
        assertArrayEquals(payload, channel.lastWrite);
        assertSame(channel, transport.getDataChannel(RTCTransport.DEFAULT_CHANNEL));
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void closeRejectsPendingReadyTasks() throws Exception {
        TeaVMRTCTransport transport = new TeaVMRTCTransport();
        Map rejectors = (Map) getField(transport, "pendingReadyRejectors");
        AtomicReference<Exception> rejected = new AtomicReference<>();
        rejectors.put(new Object(), (Consumer<Exception>) rejected::set);

        transport.close();

        assertNotNull("close() should reject pending ready tasks", rejected.get());
        assertEquals("Transport closed", rejected.get().getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void closeRejectsAllIncomingChannelWaitersExactlyOnce() throws Exception {
        TeaVMRTCTransport transport = new TeaVMRTCTransport();
        Map<String, List<TeaVMRTCTransport.ReadyTaskSettlement<RTCDataChannel>>> pending =
                (Map<String, List<TeaVMRTCTransport.ReadyTaskSettlement<RTCDataChannel>>>)
                        getField(transport, "pendingIncomingChannels");
        List<Throwable> errors = new ArrayList<>();
        for (String label : List.of("movement", "movement", "actions")) {
            pending.computeIfAbsent(label, (String key) -> new ArrayList<>()).add(
                    new TeaVMRTCTransport.ReadyTaskSettlement<>(
                            (RTCDataChannel channel) -> fail("Unexpected channel"), errors::add));
        }

        transport.close();
        transport.close();

        assertTrue(pending.isEmpty());
        assertEquals(3, errors.size());
        for (Throwable error : errors) {
            assertEquals("Transport closed", error.getMessage());
        }
    }

    @Test
    public void queuedOperationsCannotUseClosedOrReplacementPeer() throws Exception {
        TeaVMRTCTransport transport = new TeaVMRTCTransport();
        ClassLoader loader = RTCPeerConnection.class.getClassLoader();
        Class<?>[] interfaces = {RTCPeerConnection.class};
        InvocationHandler unexpectedCall = (Object proxy, Method method, Object[] args) -> {
            throw new AssertionError(method);
        };
        RTCPeerConnection first = (RTCPeerConnection) Proxy.newProxyInstance(
                loader, interfaces, unexpectedCall);
        RTCPeerConnection second = (RTCPeerConnection) Proxy.newProxyInstance(
                loader, interfaces, unexpectedCall);
        setField(transport, "peerConnection", first);
        assertSame(first, transport.requireActive(first));
        setField(transport, "peerConnection", null);
        assertThrows(IllegalStateException.class, () -> transport.requireActive(first));
        assertThrows(IllegalStateException.class, () -> transport.requireActive(null));
        setField(transport, "peerConnection", second);
        assertThrows(IllegalStateException.class, () -> transport.requireActive(first));
        assertSame(second, transport.requireActive(second));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void queuedSendCannotWriteAfterCloseOrReplacement() throws Exception {
        TeaVMRTCTransport transport = new TeaVMRTCTransport();
        ClassLoader loader = RTCPeerConnection.class.getClassLoader();
        RTCPeerConnection owner = (RTCPeerConnection) Proxy.newProxyInstance(
            loader, new Class<?>[] { RTCPeerConnection.class }, (proxy, method, args) -> {
                throw new AssertionError(method);
            });
        setField(transport, "peerConnection", owner);
        AtomicReference<String> state = new AtomicReference<>("closing");
        Class<org.ngengine.platform.teavm.webrtc.RTCDataChannel> type =
            org.ngengine.platform.teavm.webrtc.RTCDataChannel.class;
        org.ngengine.platform.teavm.webrtc.RTCDataChannel channel = type.cast(Proxy.newProxyInstance(
            loader, new Class<?>[] { type }, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getReadyState": return state.get();
                    case "hashCode": return System.identityHashCode(proxy);
                    case "equals": return proxy == args[0];
                    default: throw new AssertionError(method);
                }
            }));
        RecordingChannel wrapper = new RecordingChannel("movement");
        Map<Object, RTCDataChannel> wrappers = (Map<Object, RTCDataChannel>) getField(transport, "channelWrappers");
        wrappers.put(channel, wrapper);
        ByteBuffer payload = ByteBuffer.wrap(new byte[] { 1, 2 });
        assertThrows(IllegalStateException.class, () -> transport.sendOnActiveChannel(owner, channel, wrapper, payload));
        state.set("open");
        wrappers.put(channel, new RecordingChannel("movement"));
        assertThrows(IllegalStateException.class, () -> transport.sendOnActiveChannel(owner, channel, wrapper, payload));
        wrappers.put(channel, wrapper);
        setField(transport, "peerConnection", null);
        assertThrows(IllegalStateException.class, () -> transport.sendOnActiveChannel(owner, channel, wrapper, payload));
        assertEquals(0, payload.position());
    }

    @Test
    public void readyTaskSettlementResolvesOnlyOnce() {
        AtomicReference<String> resolved = new AtomicReference<>();
        AtomicReference<Throwable> rejected = new AtomicReference<>();
        TeaVMRTCTransport.ReadyTaskSettlement<String> settlement = new TeaVMRTCTransport.ReadyTaskSettlement<>(
            resolved::set,
            rejected::set
        );

        assertTrue(settlement.trySettle());
        settlement.resolve("open");
        assertFalse(settlement.trySettle());

        assertEquals("open", resolved.get());
        assertNull(rejected.get());
    }

    @Test
    public void readyTaskSettlementRejectsOnlyOnce() {
        AtomicReference<String> resolved = new AtomicReference<>();
        AtomicReference<Throwable> rejected = new AtomicReference<>();
        TeaVMRTCTransport.ReadyTaskSettlement<String> settlement = new TeaVMRTCTransport.ReadyTaskSettlement<>(
            resolved::set,
            rejected::set
        );
        Exception channelClosed = new Exception("Channel closed");

        assertTrue(settlement.trySettle());
        settlement.reject(channelClosed);
        assertFalse(settlement.trySettle());

        assertNull(resolved.get());
        assertSame(channelClosed, rejected.get());
    }

    @Test
    public void iceBatchStopsIfConnectionChangesWhileApplyingCandidate() throws Exception {
        List<RTCTransportIceCandidate> applied = new ArrayList<>();
        TeaVMRTCTransport transport = new TeaVMRTCTransport() {
            @Override
            void applyRemoteIceCandidate(RTCTransportIceCandidate candidate) {
                applied.add(candidate);
                try {
                    setField(this, "peerConnection", null);
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            }
        };
        RTCPeerConnection peer = (RTCPeerConnection) Proxy.newProxyInstance(
                RTCPeerConnection.class.getClassLoader(), new Class<?>[] {RTCPeerConnection.class},
                (Object proxy, Method method, Object[] args) -> {
                    throw new AssertionError(method);
                });
        List<RTCTransportIceCandidate> batch = List.of(
                new RTCTransportIceCandidate("candidate:first", "0"),
                new RTCTransportIceCandidate("candidate:second", "0"));
        setField(transport, "peerConnection", peer);
        transport.addRemoteIceCandidates(batch);
        transport.markRemoteDescriptionSet();
        assertEquals(List.of(batch.get(0)), applied);
        applied.clear();
        setField(transport, "peerConnection", peer);
        transport.addRemoteIceCandidates(batch);
        assertEquals(List.of(batch.get(0)), applied);
    }

    @Test
    public void remoteIceCandidatesWaitForRemoteDescriptionAndFlushOnce() {
        RecordingIceTransport transport = new RecordingIceTransport();
        RTCTransportIceCandidate first = new RTCTransportIceCandidate("candidate:first", "0");
        RTCTransportIceCandidate second = new RTCTransportIceCandidate("candidate:second", "0");

        transport.addRemoteIceCandidates(List.of(first, first, second));

        assertFalse(transport.isRemoteDescriptionSet());
        assertEquals(2, transport.getPendingRemoteCandidateCount());
        assertTrue(transport.appliedCandidates.isEmpty());

        transport.markRemoteDescriptionSet();

        assertTrue(transport.isRemoteDescriptionSet());
        assertEquals(0, transport.getPendingRemoteCandidateCount());
        assertEquals(List.of(first, second), transport.appliedCandidates);

        transport.addRemoteIceCandidates(List.of(first, second));
        assertEquals(List.of(first, second), transport.appliedCandidates);
    }

    @Test
    @SuppressWarnings({ "deprecation", "rawtypes", "unchecked" })
    public void deprecatedWritePreservesOrderUnderStressInBothDirections() throws Exception {
        TeaVMRTCTransport transportA = new TeaVMRTCTransport();
        TeaVMRTCTransport transportB = new TeaVMRTCTransport();
        setField(transportA, "connId", "teavm-a");
        setField(transportB, "connId", "teavm-b");

        RecordingChannel channelA = new RecordingChannel("nostr4j-teavm-a");
        RecordingChannel channelB = new RecordingChannel("nostr4j-teavm-b");
        ((Map) getField(transportA, "channelWrappers")).put(new Object(), channelA);
        ((Map) getField(transportB, "channelWrappers")).put(new Object(), channelB);

        for (int i = 0; i < STRESS_MESSAGES; i++) {
            transportA.write(ByteBuffer.wrap(("a2b:" + i).getBytes(StandardCharsets.UTF_8))).await();
            transportB.write(ByteBuffer.wrap(("b2a:" + i).getBytes(StandardCharsets.UTF_8))).await();
        }

        assertEquals(STRESS_MESSAGES, channelA.writes.size());
        assertEquals(STRESS_MESSAGES, channelB.writes.size());
        for (int i = 0; i < STRESS_MESSAGES; i++) {
            assertEquals("a2b:" + i, new String(channelA.writes.get(i), StandardCharsets.UTF_8));
            assertEquals("b2a:" + i, new String(channelB.writes.get(i), StandardCharsets.UTF_8));
        }
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(TeaVMRTCTransport target, String name, Object value) throws Exception {
        Field f = TeaVMRTCTransport.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class RecordingChannel extends RTCDataChannel {

        private final AtomicInteger writeCount = new AtomicInteger();
        private volatile byte[] lastWrite;
        private final List<byte[]> writes = new ArrayList<>();

        RecordingChannel(String name) {
            super(name, "", true, true, -1, null);
        }

        @Override
        public AsyncTask<RTCDataChannel> ready() {
            return ImmediateAsyncTask.completed(this);
        }

        @Override
        public AsyncTask<Void> write(ByteBuffer message) {
            byte[] data = new byte[message.remaining()];
            message.duplicate().get(data);
            lastWrite = data;
            writeCount.incrementAndGet();
            writes.add(data);
            return ImmediateAsyncTask.completed(null);
        }

        @Override
        public AsyncTask<Number> getMaxMessageSize() {
            return ImmediateAsyncTask.completed(0);
        }

        @Override
        public AsyncTask<Number> getAvailableAmount() {
            return ImmediateAsyncTask.completed(0);
        }

        @Override
        public AsyncTask<Number> getBufferedAmount() {
            return ImmediateAsyncTask.completed(0);
        }

        @Override
        public AsyncTask<Void> setBufferedAmountLowThreshold(int threshold) {
            return ImmediateAsyncTask.completed(null);
        }

        @Override
        public AsyncTask<Void> close() {
            return ImmediateAsyncTask.completed(null);
        }
    }

    private static final class RecordingIceTransport extends TeaVMRTCTransport {

        private final List<RTCTransportIceCandidate> appliedCandidates = new ArrayList<>();

        @Override
        void applyRemoteIceCandidate(RTCTransportIceCandidate candidate) {
            if (appliedCandidates.contains(candidate)) {
                return;
            }
            appliedCandidates.add(candidate);
        }
    }

    private static final class ImmediateAsyncTask<T> implements AsyncTask<T> {

        private final T value;
        private final Throwable error;

        private ImmediateAsyncTask(T value, Throwable error) {
            this.value = value;
            this.error = error;
        }

        static <T> ImmediateAsyncTask<T> completed(T value) {
            return new ImmediateAsyncTask<>(value, null);
        }

        static <T> ImmediateAsyncTask<T> failed(Throwable error) {
            return new ImmediateAsyncTask<>(null, error);
        }

        @Override
        public void cancel() {}

        @Override
        public boolean isDone() {
            return true;
        }

        @Override
        public boolean isFailed() {
            return error != null;
        }

        @Override
        public boolean isSuccess() {
            return error == null;
        }

        @Override
        public T await() throws Exception {
            if (error == null) return value;
            if (error instanceof Exception) throw (Exception) error;
            throw new RuntimeException(error);
        }

        @Override
        public <R> AsyncTask<R> then(ThrowableFunction<T, R> func2) {
            if (error != null) return failed(error);
            try {
                return completed(func2.apply(value));
            } catch (Throwable t) {
                return failed(t);
            }
        }

        @Override
        public <R> AsyncTask<R> compose(ThrowableFunction<T, AsyncTask<R>> func2) {
            if (error != null) return failed(error);
            try {
                return func2.apply(value);
            } catch (Throwable t) {
                return failed(t);
            }
        }

        @Override
        public AsyncTask<T> catchException(Consumer<Throwable> func2) {
            if (error != null) func2.accept(error);
            return this;
        }
    }
}
