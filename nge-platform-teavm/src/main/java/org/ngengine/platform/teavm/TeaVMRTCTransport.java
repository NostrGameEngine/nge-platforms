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

import static org.ngengine.platform.NGEUtils.dbg;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;
import org.ngengine.platform.teavm.webrtc.RTCIceCandidate;
import org.ngengine.platform.teavm.webrtc.RTCPeerConnection;
import org.ngengine.platform.teavm.webrtc.RTCSessionDescription;
import org.ngengine.platform.transport.RTCDataChannel;
import org.ngengine.platform.transport.RTCTransport;
import org.ngengine.platform.transport.RTCTransportIceCandidate;
import org.ngengine.platform.transport.RTCTransportListener;

public class TeaVMRTCTransport implements RTCTransport {

    private static final Logger logger = Logger.getLogger(TeaVMRTCTransport.class.getName());

    private final List<RTCTransportListener> listeners = new CopyOnWriteArrayList<>();
    private final List<RTCTransportIceCandidate> trackedRemoteCandidates = new CopyOnWriteArrayList<>();
    private final List<RTCTransportIceCandidate> pendingRemoteCandidates = new CopyOnWriteArrayList<>();
    private final Map<String, List<ReadyTaskSettlement<RTCDataChannel>>> pendingIncomingChannels =
            new ConcurrentHashMap<>();
    private final Map<org.ngengine.platform.teavm.webrtc.RTCDataChannel, RTCDataChannel> channelWrappers =
        new ConcurrentHashMap<>();
    private final Map<org.ngengine.platform.teavm.webrtc.RTCDataChannel, AsyncTask<RTCDataChannel>> channelReadyTasks =
        new ConcurrentHashMap<>();
    private final Map<org.ngengine.platform.teavm.webrtc.RTCDataChannel, Consumer<Exception>> pendingReadyRejectors =
        new ConcurrentHashMap<>();

    private String connId;
    private volatile boolean isInitiator;
    private volatile boolean connected;
    private volatile boolean remoteDescriptionSet;
    private volatile RTCPeerConnection peerConnection;
    private AsyncExecutor asyncExecutor;
    private Duration p2pAttemptTimeout;

    public TeaVMRTCTransport() {}

    static final class ReadyTaskSettlement<T> {

        private final AtomicBoolean settled = new AtomicBoolean(false);
        private final Consumer<T> resolve;
        private final Consumer<Throwable> reject;

        ReadyTaskSettlement(Consumer<T> resolve, Consumer<Throwable> reject) {
            this.resolve = Objects.requireNonNull(resolve);
            this.reject = Objects.requireNonNull(reject);
        }

        boolean trySettle() {
            return settled.compareAndSet(false, true);
        }

        void resolve(T value) {
            resolve.accept(value);
        }

        void reject(Throwable error) {
            reject.accept(error);
        }
    }

    @Override
    public void start(Duration p2pAttemptTimeout, AsyncExecutor executor, String connId, Collection<String> stunServers) {
        this.p2pAttemptTimeout = p2pAttemptTimeout;
        this.connId = connId;
        this.asyncExecutor = executor;
        this.connected = false;
        this.isInitiator = false;
        this.remoteDescriptionSet = false;
        this.trackedRemoteCandidates.clear();
        this.pendingRemoteCandidates.clear();

        String[] iceUrls = stunServers.stream().map(server -> "stun:" + server).toArray(String[]::new);

        logger.finer("Using STUN servers: " + stunServers);

        this.peerConnection = TeaVMBinds.rtcCreatePeerConnection(iceUrls);
        TeaVMBinds.rtcInitPeerEventQueue(this.peerConnection);
        logger.finer("RTCPeerConnection created with ID: " + connId);

        RTCPeerConnection startedConnection = this.peerConnection;
        this.asyncExecutor.run(() -> {
                pumpPeerEvents(startedConnection);
                return null;
            })
            .catchException(error -> logger.log(Level.WARNING, "RTC peer event pump failed", error));

        this.asyncExecutor.runLater(
                () -> {
                    if (peerConnection != startedConnection || connected) {
                        return null;
                    }
                    logger.finer("RTC Connection attempt timed out, closing connection");
                    for (RTCTransportListener listener : listeners) {
                        try {
                            listener.onRTCDisconnected("timeout");
                        } catch (Exception e) {
                            logger.log(Level.WARNING, "Error sending timeout notification", e);
                        }
                    }
                    if (peerConnection == startedConnection) {
                        close();
                    }
                    return null;
                },
                Objects.requireNonNull(this.p2pAttemptTimeout).toMillis(),
                TimeUnit.MILLISECONDS
            );
    }

    private void pumpPeerEvents(RTCPeerConnection connection) {
        try {
            while (peerConnection == connection) {
                int eventType = TeaVMBinds.rtcPeerEventType(connection);
                if (eventType == 0) {
                    TeaVMBinds.eventQueueWaitPromise(connection).await();
                    continue;
                }
                try {
                    if (eventType == 1) {
                        notifyLocalCandidate(TeaVMBinds.rtcPeerEventCandidate(connection));
                    } else if (eventType == 2) {
                        String state = TeaVMBinds.rtcPeerEventState(connection);
                        logger.finer("ICE connection state changed: " + state);
                        if ("failed".equals(state)) {
                            // Disposing the event queue also discards the connection-state event.
                            // Notify the owner first so it can switch to its relay transport.
                            notifyConnectionState(state);
                            if (peerConnection == connection) {
                                close();
                            }
                        }
                    } else if (eventType == 3) {
                        String state = TeaVMBinds.rtcPeerEventState(connection);
                        notifyConnectionState(state);
                        if (peerConnection == connection
                                && ("failed".equals(state) || "closed".equals(state))) {
                            close();
                        }
                    } else if (eventType == 4) {
                        org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel = TeaVMBinds.rtcPeerEventChannel(
                            connection
                        );
                        String label = nativeChannel.getLabel();
                        configureChannel(nativeChannel).observeCompletion(
                                (RTCDataChannel channel) -> settleIncoming(connection, label, channel, null),
                                (Throwable error) -> settleIncoming(connection, label, null, error));
                    }
                } finally {
                    TeaVMBinds.rtcPeerConsumeEvent(connection);
                }
            }
        } finally {
            TeaVMBinds.eventQueueDispose(connection);
        }
    }

    private void notifyLocalCandidate(RTCIceCandidate candidate) {
        if (candidate == null) {
            return;
        }
        logger.fine("Local ICE candidate: " + candidate.getCandidate());
        for (RTCTransportListener listener : listeners) {
            try {
                listener.onLocalRTCIceCandidate(new RTCTransportIceCandidate(candidate.getCandidate(), candidate.getSdpMid()));
            } catch (Exception e) {
                logger.log(Level.WARNING, "Error sending local candidate", e);
            }
        }
    }

    private void notifyConnectionState(String state) {
        logger.fine("Connection state changed: " + state);
        if ("connected".equals(state)) {
            this.connected = true;
            for (RTCTransportListener listener : listeners) {
                try {
                    listener.onRTCConnected();
                } catch (Exception e) {
                    logger.log(Level.WARNING, "Error notifying connection", e);
                }
            }
        } else if ("disconnected".equals(state) || "failed".equals(state) || "closed".equals(state)) {
            this.connected = false;
            for (RTCTransportListener listener : listeners) {
                try {
                    listener.onRTCDisconnected(state);
                } catch (Exception e) {
                    logger.log(Level.WARNING, "Error notifying disconnect", e);
                }
            }
        }
    }

    private RTCDataChannel wrapChannel(org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel) {
        RTCPeerConnection owner = peerConnection;
        String protocol = TeaVMBinds.rtcDataChannelGetProtocol(nativeChannel);
        boolean ordered = TeaVMBinds.rtcDataChannelIsOrdered(nativeChannel);
        boolean reliable = TeaVMBinds.rtcDataChannelIsReliable(nativeChannel);
        int maxRetransmits = TeaVMBinds.rtcDataChannelGetMaxRetransmits(nativeChannel);
        int maxPacketLifeTimeMs = TeaVMBinds.rtcDataChannelGetMaxPacketLifeTime(nativeChannel);
        Duration maxPacketLifeTime = maxPacketLifeTimeMs >= 0 ? Duration.ofMillis(maxPacketLifeTimeMs) : null;

        return channelWrappers.computeIfAbsent(
            nativeChannel,
            channel ->
                new RTCDataChannel(channel.getLabel(), protocol, ordered, reliable, maxRetransmits, maxPacketLifeTime) {
                    @Override
                    public AsyncTask<RTCDataChannel> ready() {
                        if (owner == null || peerConnection != owner || channelWrappers.get(nativeChannel) != this) {
                            return AsyncTask.failed(new IllegalStateException("Data channel detached"));
                        }
                        String state = nativeChannel.getReadyState();
                        if ("open".equals(state)) {
                            return AsyncTask.completed(this);
                        }
                        AsyncTask<RTCDataChannel> readyTask = channelReadyTasks.get(nativeChannel);
                        if ("connecting".equals(state) && readyTask != null) {
                            return readyTask;
                        }
                        return AsyncTask.failed(new IllegalStateException("Data channel is not being opened"));
                    }

                    @Override
                    public AsyncTask<Void> write(ByteBuffer message) {
                        NGEPlatform platform = NGEUtils.getPlatform();
                        ByteBuffer payload = message.slice();
                        return ready()
                            .compose(_ignored ->
                                platform.promisify(
                                    (res, rej) -> {
                                        try {
                                            sendOnActiveChannel(owner, channel, this, payload);
                                            res.accept(null);
                                        } catch (IllegalStateException closed) {
                                            rej.accept(closed);
                                        } catch (Throwable e) {
                                            logger.log(Level.WARNING, "Error sending message", e);
                                            rej.accept(e);
                                        }
                                    },
                                    asyncExecutor
                                )
                            );
                    }

                    @Override
                    public AsyncTask<Number> getMaxMessageSize() {
                        return AsyncTask.completed(TeaVMBinds.rtcGetMaxMessageSize(peerConnection));
                    }

                    @Override
                    public AsyncTask<Number> getAvailableAmount() {
                        return AsyncTask.completed(TeaVMBinds.rtcDataChannelGetAvailableAmount(peerConnection, channel));
                    }

                    @Override
                    public AsyncTask<Number> getBufferedAmount() {
                        return AsyncTask.completed(TeaVMBinds.rtcDataChannelGetBufferedAmount(channel));
                    }

                    @Override
                    public AsyncTask<Void> setBufferedAmountLowThreshold(int threshold) {
                        return AsyncTask.create((res, rej) -> {
                            try {
                                TeaVMBinds.rtcDataChannelSetBufferedAmountLowThreshold(channel, threshold);
                                res.accept(null);
                            } catch (Throwable e) {
                                rej.accept(e);
                            }
                        });
                    }

                    @Override
                    public AsyncTask<Void> close() {
                        return AsyncTask.create((res, rej) -> {
                            try {
                                removeChannelReferences(channel);
                                channel.close();
                                res.accept(null);
                            } catch (Throwable e) {
                                rej.accept(e);
                            }
                        });
                    }
                }
        );
    }

    private void removeChannelReferences(org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel) {
        channelReadyTasks.remove(nativeChannel);
        channelWrappers.remove(nativeChannel);
        TeaVMBinds.eventQueueDispose(nativeChannel);
    }

    public String getName() {
        return connId;
    }

    private String resolveChannelLabel(String name) {
        return (name == null || name.isEmpty()) ? defaultChannelLabel() : name;
    }

    private void settleIncoming(RTCPeerConnection connection, String label, RTCDataChannel channel,
            Throwable error) {
        if (connection != peerConnection) {
            return;
        }
        List<ReadyTaskSettlement<RTCDataChannel>> waiters = pendingIncomingChannels.remove(label);
        if (waiters == null) {
            return;
        }
        for (ReadyTaskSettlement<RTCDataChannel> waiter : waiters) {
            try {
                if (error != null) {
                    waiter.reject(error);
                } else if (connection != peerConnection) {
                    waiter.reject(new IllegalStateException("Transport closed"));
                } else {
                    waiter.resolve(channel);
                }
            } catch (Throwable t) {
                logger.log(Level.WARNING, "Error resolving pending incoming channel waiter", t);
            }
        }
    }

    // Every await can yield to close() and even a subsequent start() on the same transport.
    RTCPeerConnection requireActive(RTCPeerConnection connection) {
        if (connection == null || connection != peerConnection) {
            throw new IllegalStateException("Transport closed");
        }
        return connection;
    }

    void sendOnActiveChannel(
        RTCPeerConnection owner,
        org.ngengine.platform.teavm.webrtc.RTCDataChannel channel,
        RTCDataChannel wrapper,
        ByteBuffer payload
    ) {
        // The channel may close between ready() and the executor running this write.
        requireActive(owner);
        if (channelWrappers.get(channel) != wrapper || !"open".equals(channel.getReadyState())) {
            throw new IllegalStateException("Data channel is no longer open");
        }
        channel.send(TeaVMPlatform.directInput(payload));
    }

    private AsyncTask<RTCDataChannel> configureChannel(org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel) {
        AsyncTask<RTCDataChannel> existingReadyTask = channelReadyTasks.get(nativeChannel);
        if (existingReadyTask != null) {
            return existingReadyTask;
        }

        NGEPlatform platform = NGEUtils.getPlatform();
        RTCDataChannel wrapper = wrapChannel(nativeChannel);
        AsyncTask<RTCDataChannel> readyTask = platform.wrapPromise((resReady, rejReady) -> {
            ReadyTaskSettlement<RTCDataChannel> settlement = new ReadyTaskSettlement<>(resReady, rejReady);

            Runnable completeReady = () -> {
                if (!settlement.trySettle()) {
                    return;
                }
                pendingReadyRejectors.remove(nativeChannel);
                logger.fine("Data channel opened: " + wrapper.getName());
                for (RTCTransportListener listener : listeners) {
                    try {
                        listener.onRTCChannelReady(wrapper);
                    } catch (Exception e) {
                        logger.log(Level.WARNING, "Error notifying channel ready", e);
                    }
                }
                settlement.resolve(wrapper);
            };

            Consumer<Exception> failReady = error -> {
                if (!settlement.trySettle()) {
                    return;
                }
                pendingReadyRejectors.remove(nativeChannel);
                settlement.reject(error);
            };
            pendingReadyRejectors.put(nativeChannel, failReady);

            TeaVMBinds.rtcInitDataChannelEventQueue(nativeChannel);
            this.asyncExecutor.run(() -> {
                    pumpDataChannelEvents(nativeChannel, wrapper, completeReady, failReady);
                    return null;
                })
                .catchException(error -> logger.log(Level.WARNING, "RTC data channel event pump failed", error));

            this.asyncExecutor.runLater(
                    () -> {
                        if (!"open".equals(nativeChannel.getReadyState())) {
                            logger.finer("Data channel failed to open in time, closing channel");
                            failReady.accept(new Exception("Channel open timeout"));
                            try {
                                wrapper.close();
                            } catch (Exception e) {
                                logger.log(Level.FINER, "Error closing channel", e);
                            }
                        } else {
                            logger.fine("Data channel is open: " + wrapper.getName());
                            completeReady.run();
                        }
                        return null;
                    },
                    Objects.requireNonNull(this.p2pAttemptTimeout).toMillis(),
                    TimeUnit.MILLISECONDS
                );

            if ("open".equals(nativeChannel.getReadyState())) {
                logger.fine("Data channel already opened: " + wrapper.getName());
                completeReady.run();
            }
        });
        channelReadyTasks.put(nativeChannel, readyTask);
        return readyTask;
    }

    private void pumpDataChannelEvents(
        org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel,
        RTCDataChannel wrapper,
        Runnable completeReady,
        Consumer<Exception> failReady
    ) {
        try {
            while (channelWrappers.get(nativeChannel) == wrapper) {
                int eventType = TeaVMBinds.rtcDataChannelEventType(nativeChannel);
                if (eventType == 0) {
                    if ("closed".equals(nativeChannel.getReadyState())) {
                        notifyChannelClosed(nativeChannel, wrapper, failReady);
                        return;
                    }
                    TeaVMBinds.eventQueueWaitPromise(nativeChannel).await();
                    continue;
                }
                try {
                    if (eventType == 1) {
                        completeReady.run();
                    } else if (eventType == 2) {
                        notifyChannelClosed(nativeChannel, wrapper, failReady);
                        return;
                    } else if (eventType == 3) {
                        String message = TeaVMBinds.rtcDataChannelEventError(nativeChannel);
                        Exception channelError = new Exception(message);
                        logger.log(Level.WARNING, "Data channel error: " + message);
                        for (RTCTransportListener listener : listeners) {
                            try {
                                listener.onRTCChannelError(wrapper, channelError);
                            } catch (Exception e) {
                                logger.log(Level.WARNING, "Error notifying channel error", e);
                            }
                        }
                        failReady.accept(channelError);
                    } else if (eventType == 4) {
                        for (RTCTransportListener listener : listeners) {
                            try {
                                listener.onRTCBufferedAmountLow(wrapper);
                            } catch (Exception e) {
                                logger.log(Level.WARNING, "Error notifying buffered amount low", e);
                            }
                        }
                    } else if (eventType == 5) {
                        int length = TeaVMBinds.rtcDataChannelEventBinaryLength(nativeChannel);
                        ByteBuffer byteBuffer = NGEUtils.getPlatform().getNativeAllocator().malloc(Math.max(1, length));
                        byteBuffer.clear();
                        byteBuffer.limit(length);
                        int written = TeaVMBinds.rtcReadDataChannelBinaryEvent(nativeChannel, byteBuffer);
                        byteBuffer.position(0);
                        byteBuffer.limit(written);
                        assert dbg(() -> logger.finest("Received message on channel " + wrapper.getName()));
                        for (RTCTransportListener listener : listeners) {
                            try {
                                listener.onRTCBinaryMessage(wrapper, byteBuffer.asReadOnlyBuffer());
                            } catch (Exception e) {
                                logger.log(Level.WARNING, "Error handling message", e);
                            }
                        }
                    }
                } finally {
                    TeaVMBinds.rtcDataChannelConsumeEvent(nativeChannel);
                }
            }
        } finally {
            TeaVMBinds.eventQueueDispose(nativeChannel);
        }
    }

    private void notifyChannelClosed(
        org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel,
        RTCDataChannel wrapper,
        Consumer<Exception> failReady
    ) {
        logger.fine("Data channel closed: " + wrapper.getName());
        removeChannelReferences(nativeChannel);
        for (RTCTransportListener listener : listeners) {
            try {
                listener.onRTCChannelClosed(wrapper);
            } catch (Exception e) {
                logger.log(Level.WARNING, "Error notifying channel close", e);
            }
        }
        failReady.accept(new Exception("Channel closed"));
    }

    @Override
    public AsyncTask<String> listen() {
        RTCPeerConnection connection = peerConnection;
        if (connection == null) {
            return AsyncTask.failed(new IllegalStateException("Transport closed"));
        }
        this.isInitiator = true;
        NGEPlatform platform = NGEUtils.getPlatform();
        return platform.promisify(
            (res, rej) -> {
                try {
                    org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel = TeaVMBinds.rtcCreateDataChannel(
                        requireActive(connection),
                        defaultChannelLabel(),
                        null,
                        true,
                        true,
                        0,
                        -1
                    );
                    configureChannel(nativeChannel)
                        .catchException(e -> logger.log(Level.WARNING, "Error configuring channel", e));

                    RTCSessionDescription offer = TeaVMBindsAsync.rtcCreateOffer(requireActive(connection));
                    TeaVMBindsAsync.rtcSetLocalDescription(
                            requireActive(connection), offer.getSdp(), "offer");
                    requireActive(connection);
                    logger.fine("Default channel created, offer ready");
                    res.accept(offer.getSdp());
                } catch (Throwable e) {
                    rej.accept(e);
                }
            },
            this.asyncExecutor
        );
    }

    @Override
    public AsyncTask<RTCDataChannel> createDataChannel(
        String name,
        String protocol,
        boolean ordered,
        boolean reliable,
        int maxRetransmits,
        Duration maxPacketLifeTime
    ) {
        RTCPeerConnection connection = peerConnection;
        if (connection == null) {
            return AsyncTask.failed(new IllegalStateException("Transport closed"));
        }
        NGEPlatform platform = NGEUtils.getPlatform();
        String label = resolveChannelLabel(name);
        RTCDataChannel existing = getDataChannel(label);
        if (existing != null) {
            logger.fine("createDataChannel returning existing channel: " + label);
            return existing.ready();
        }

        if (!this.isInitiator) {
            logger.fine("Non-initiator createDataChannel is awaiting incoming channel: " + label);
            // Register immediately, before the next browser event can open or close the channel.
            return platform.wrapPromise((Consumer<RTCDataChannel> resolve, Consumer<Throwable> reject) -> {
                requireActive(connection);
                pendingIncomingChannels.computeIfAbsent(label, (String key) -> new CopyOnWriteArrayList<>())
                        .add(new ReadyTaskSettlement<>(resolve, reject));
            });
        }

        return platform.promisify(
            (res, rej) -> {
                try {
                    int maxPacketLifeTimeMs = maxPacketLifeTime == null ? -1 : (int) maxPacketLifeTime.toMillis();
                    org.ngengine.platform.teavm.webrtc.RTCDataChannel nativeChannel = TeaVMBinds.rtcCreateDataChannel(
                        requireActive(connection),
                        label,
                        protocol,
                        ordered,
                        reliable,
                        maxRetransmits,
                        maxPacketLifeTimeMs
                    );
                    configureChannel(nativeChannel)
                        .catchException(rej::accept)
                        .then(channel -> {
                            res.accept(channel);
                            return null;
                        });
                } catch (Throwable e) {
                    rej.accept(e);
                }
            },
            this.asyncExecutor
        );
    }

    @Override
    public AsyncTask<String> connect(String offerOrAnswer) {
        RTCPeerConnection connection = peerConnection;
        if (connection == null) {
            return AsyncTask.failed(new IllegalStateException("Transport closed"));
        }
        NGEPlatform platform = NGEUtils.getPlatform();

        if (this.isInitiator) {
            logger.fine("Connect as initiator, use answer");
            return platform.promisify(
                (res, rej) -> {
                    try {
                        TeaVMBindsAsync.rtcSetRemoteDescription(
                                requireActive(connection), offerOrAnswer, "answer");
                        requireActive(connection);
                        markRemoteDescriptionSet();
                        requireActive(connection);
                        res.accept(null);
                    } catch (Throwable e) {
                        rej.accept(e);
                    }
                },
                this.asyncExecutor
            );
        }

        logger.fine("Connect using offer");
        return platform.promisify(
            (res, rej) -> {
                try {
                    TeaVMBindsAsync.rtcSetRemoteDescription(
                            requireActive(connection), offerOrAnswer, "offer");
                    requireActive(connection);
                    markRemoteDescriptionSet();
                    RTCSessionDescription answer = TeaVMBindsAsync.rtcCreateAnswer(requireActive(connection));
                    TeaVMBindsAsync.rtcSetLocalDescription(
                            requireActive(connection), answer.getSdp(), "answer");
                    requireActive(connection);
                    logger.fine("Answer ready");
                    res.accept(answer.getSdp());
                } catch (Throwable e) {
                    rej.accept(e);
                }
            },
            this.asyncExecutor
        );
    }

    @Override
    public void addRemoteIceCandidates(Collection<RTCTransportIceCandidate> candidates) {
        RTCPeerConnection connection = peerConnection;
        for (RTCTransportIceCandidate candidate : candidates) {
            if (connection != peerConnection) {
                return;
            }
            if (trackedRemoteCandidates.contains(candidate) || pendingRemoteCandidates.contains(candidate)) {
                continue;
            }
            if (!remoteDescriptionSet) {
                logger.fine("Queueing remote candidate until the remote description is set: " + candidate);
                pendingRemoteCandidates.add(candidate);
                continue;
            }
            applyRemoteIceCandidate(candidate);
        }
    }

    void markRemoteDescriptionSet() {
        RTCPeerConnection connection = peerConnection;
        remoteDescriptionSet = true;
        List<RTCTransportIceCandidate> queued = new ArrayList<>(pendingRemoteCandidates);
        pendingRemoteCandidates.clear();
        for (RTCTransportIceCandidate candidate : queued) {
            if (connection != peerConnection) {
                return;
            }
            applyRemoteIceCandidate(candidate);
        }
    }

    void applyRemoteIceCandidate(RTCTransportIceCandidate candidate) {
        RTCPeerConnection connection = peerConnection;
        if (connection == null || trackedRemoteCandidates.contains(candidate)) {
            return;
        }
        logger.fine("Adding remote candidate: " + candidate);
        try {
            RTCIceCandidate iceCandidate = TeaVMBinds.rtcCreateIceCandidate(candidate.getCandidate(), candidate.getSdpMid());
            TeaVMBindsAsync.rtcAddIceCandidate(connection, iceCandidate);
            if (connection == peerConnection) {
                trackedRemoteCandidates.add(candidate);
            }
        } catch (Throwable e) {
            logger.log(Level.WARNING, "Error adding ICE candidate", e);
        }
    }

    boolean isRemoteDescriptionSet() {
        return remoteDescriptionSet;
    }

    int getPendingRemoteCandidateCount() {
        return pendingRemoteCandidates.size();
    }

    @Override
    public void addListener(RTCTransportListener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    @Override
    public void removeListener(RTCTransportListener listener) {
        listeners.remove(listener);
    }

    @Override
    public RTCDataChannel getDataChannel(String name) {
        if (name == RTCTransport.DEFAULT_CHANNEL) name = defaultChannelLabel();
        for (RTCDataChannel channel : channelWrappers.values()) {
            if (name.equals(channel.getName())) {
                return channel;
            }
        }
        return null;
    }

    @Override
    public boolean isConnected() {
        return this.connected;
    }

    @Override
    public void close() {
        RTCPeerConnection connection = this.peerConnection;
        this.peerConnection = null;
        this.connected = false;
        Exception transportClosed = new Exception("Transport closed");
        for (String label : new ArrayList<>(pendingIncomingChannels.keySet())) {
            settleIncoming(null, label, null, transportClosed);
        }
        for (Consumer<Exception> rejector : new CopyOnWriteArrayList<>(pendingReadyRejectors.values())) {
            try {
                rejector.accept(transportClosed);
            } catch (Exception e) {
                logger.log(Level.FINE, "Error rejecting pending ready task", e);
            }
        }
        pendingReadyRejectors.clear();

        // Disposing the event queue can resume a channel pump inline and remove its wrapper.
        // Older Wasm runtimes have fail-fast ConcurrentHashMap iterators.
        for (org.ngengine.platform.teavm.webrtc.RTCDataChannel channel
                : new ArrayList<>(channelWrappers.keySet())) {
            try {
                TeaVMBinds.eventQueueDispose(channel);
                channel.close();
            } catch (Exception e) {
                logger.log(Level.FINE, "Error closing data channel", e);
            }
        }
        channelReadyTasks.clear();
        channelWrappers.clear();
        pendingRemoteCandidates.clear();
        trackedRemoteCandidates.clear();
        remoteDescriptionSet = false;

        if (connection != null) {
            TeaVMBinds.eventQueueDispose(connection);
            connection.close();
        }

        if (this.asyncExecutor != null) {
            this.asyncExecutor.close();
        }
    }
}
