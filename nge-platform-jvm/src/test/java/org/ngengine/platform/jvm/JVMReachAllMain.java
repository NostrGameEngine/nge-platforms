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

import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;
import org.ngengine.platform.VStore;
import org.ngengine.platform.transport.RTCTransport;
import org.ngengine.platform.transport.WebsocketTransport;

/**
 * Best-effort reachability harness for GraalVM metadata generation.
 * It intentionally exercises broad JVM platform code paths and reflection access.
 */
public final class JVMReachAllMain {

    private static final boolean INCLUDE_NATIVE_RTC =
        Boolean.getBoolean("nge.reachall.includeNativeRtc") ||
        Boolean.parseBoolean(System.getenv().getOrDefault("NGE_REACHALL_INCLUDE_NATIVE_RTC", "false"));

    private JVMReachAllMain() {}

    public static void main(String[] args) throws Exception {
        JVMAsyncPlatform platform = new JVMAsyncPlatform();
        try {
            NGEPlatform.set(platform);
        } catch (IllegalStateException ignored) {
            // Platform may already be initialized in-process by previous calls.
        }

        exerciseReflectionSurface();
        exerciseDirectReflectionInvocations(platform);
        exerciseDirectInvocations(platform);
        exerciseCryptoAndEncoding(platform);
        exerciseAllocators(platform);
        exerciseAllocatorGuardHooks(platform);
        exerciseAsyncAndTasks(platform);
        exerciseStorage(platform);
        exerciseTransports(platform);
        exerciseHttpRequests(platform);
        exerciseClipboardAndBrowser(platform);
        exerciseUtilityClasses(platform);
        exerciseNetworkSecurity(platform);
    }

    private static void exerciseCryptoAndEncoding(JVMAsyncPlatform platform) {
        byte[] message = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        String messageHex = NGEUtils.bytesToHex(message);
        byte[] privateKey = platform.generatePrivateKey();
        byte[] publicKey = platform.genPubKey(privateKey);

        safeRun("sha256-string", () -> platform.sha256("reach-all"));
        safeRun("sha256-bytes", () -> platform.sha256(message));
        safeRun("sha256-byte-buffer", () -> platform.sha256(ByteBuffer.wrap(message)));
        safeRun("to-json-collection", () -> platform.toJSON(List.of("a", "b", "c")));
        safeRun(
            "to-json-map",
            () -> {
                Map<String, Object> map = new HashMap<>();
                map.put("ok", true);
                map.put("n", 1);
                return platform.toJSON(map);
            }
        );
        safeRun("from-json", () -> platform.fromJSON("{\"name\":\"reach\"}", ReachDto.class));
        safeRun(
            "sign-verify",
            () -> {
                String sig = platform.schnorrSign(messageHex, privateKey);
                return platform.schnorrVerify(messageHex, sig, publicKey);
            }
        );
        safeRun(
            "prepared-schnorr-signer",
            () -> {
                ByteBuffer key = ByteBuffer.wrap(privateKey);
                org.ngengine.platform.SchnorrSigner signer = platform.createSchnorrSigner(key::asReadOnlyBuffer);
                String signature = await(signer.sign(messageHex));
                return platform.schnorrVerify(messageHex, signature, publicKey);
            }
        );
        safeRun(
            "bc-ecdsa-keypair",
            () -> {
                if (Security.getProvider("BC") == null) {
                    Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
                }
                KeyPairGenerator kpg = KeyPairGenerator.getInstance("ECDSA", "BC");
                kpg.initialize(256);
                return kpg.generateKeyPair();
            }
        );
        safeRun(
            "bc-ecdsa-reflect-touch",
            () -> {
                Class<?> clazz = Class.forName("org.bouncycastle.jcajce.provider.asymmetric.ec.KeyPairGeneratorSpi$ECDSA");
                touchClassReflection(clazz);
                return null;
            }
        );
        safeRun("secp256k1-shared-secret", () -> platform.secp256k1SharedSecret(privateKey, publicKey));
        safeRun(
            "secp256k1-sign-recover",
            () -> {
                org.ngengine.platform.secp256k1.Secp256k1RecoverableSignature signature = platform.secp256k1SignRecoverable(
                    message,
                    privateKey
                );
                byte[] recovered = platform.secp256k1RecoverPublicKey(
                    message,
                    signature.getSignature64(),
                    signature.getRecoveryId(),
                    true
                );
                return platform.secp256k1PublicKeyVerify(recovered);
            }
        );
        safeRun(
            "secp256k1-key-validation",
            () -> {
                platform.secp256k1PrivateKeyVerify(privateKey);
                byte[] compressed = platform.secp256k1PublicKeyCreate(privateKey, true);
                byte[] uncompressed = platform.secp256k1PublicKeyCreate(privateKey, false);
                return platform.secp256k1PublicKeyVerify(compressed) && platform.secp256k1PublicKeyVerify(uncompressed);
            }
        );
        safeRun("hmac", () -> platform.hmac(platform.randomBytes(32), message, "suffix".getBytes(StandardCharsets.UTF_8)));
        safeRun(
            "hmac-byte-buffer",
            () -> platform.hmac(ByteBuffer.wrap(platform.randomBytes(32)), ByteBuffer.wrap(message), ByteBuffer.allocate(0))
        );
        safeRun(
            "hkdf",
            () -> {
                byte[] prk = platform.hkdf_extract(null, message);
                return platform.hkdf_expand(prk, "info".getBytes(StandardCharsets.UTF_8), 32);
            }
        );
        safeRun("base64", () -> platform.base64decode(platform.base64encode(message)));
        safeRun("chacha20", () -> platform.chacha20(platform.randomBytes(32), platform.randomBytes(12), message, true));
        safeRun(
            "xchacha20poly1305",
            () -> {
                byte[] key = platform.randomBytes(32);
                byte[] nonce = platform.randomBytes(24);
                byte[] aad = "aad".getBytes(StandardCharsets.UTF_8);
                byte[] enc = platform.xchacha20poly1305(key, nonce, message, aad, true);
                return platform.xchacha20poly1305(key, nonce, enc, aad, false);
            }
        );
        safeRun(
            "aes256cbc",
            () -> {
                byte[] key = platform.randomBytes(32);
                byte[] iv = platform.randomBytes(16);
                byte[] enc = platform.aes256cbc(key, iv, message, true);
                return platform.aes256cbc(key, iv, enc, false);
            }
        );
        safeRun(
            "scrypt",
            () ->
                platform.scrypt("pw".getBytes(StandardCharsets.UTF_8), "salt".getBytes(StandardCharsets.UTF_8), 1024, 8, 1, 32)
        );
        safeRun("nfkc", () -> platform.nfkc("ＡＢＣ"));
        safeRun("timestamp", platform::getTimestampSeconds);
        safeRun("random-bytes", () -> platform.randomBytes(32));
        safeRun("platform-name", platform::getPlatformName);
        safeRun("loopback-check", () -> platform.isLoopbackAddress(URI.create("http://127.0.0.1:8080")));
        safeRun(
            "open-resource",
            () -> {
                try (InputStream in = platform.openResource("META-INF/MANIFEST.MF")) {
                    return in != null;
                }
            }
        );
    }

    private static void exerciseAllocators(JVMAsyncPlatform platform) {
        safeRun(
            "allocator-malloc-free",
            () -> {
                ByteBuffer buf = platform.getNativeAllocator().malloc(64);
                platform.getNativeAllocator().free(buf);
                return null;
            }
        );
        safeRun(
            "allocator-calloc-realloc-free",
            () -> {
                ByteBuffer buf = platform.getNativeAllocator().calloc(1, 64);
                ByteBuffer resized = platform.getNativeAllocator().realloc(buf, 128);
                platform.getNativeAllocator().free(resized);
                return null;
            }
        );
        safeRun(
            "allocator-guard-before",
            () -> {
                JVMNGEAllocatorGuard.beforeAlloc(128);
                JVMNGEAllocatorGuard.notifyGC();
                return null;
            }
        );
        safeRun(
            "allocator-raw-and-aligned",
            () -> {
                org.ngengine.platform.NGEAllocator allocator = platform.getNativeAllocator();
                allocator.mallocFunctionPointer();
                allocator.callocFunctionPointer();
                allocator.reallocFunctionPointer();
                allocator.freeFunctionPointer();
                allocator.alignedAllocFunctionPointer();
                allocator.alignedFreeFunctionPointer();
                long malloc = allocator.mallocRaw(64);
                long calloc = allocator.callocRaw(2, 32);
                long resized = allocator.reallocRaw(malloc, 128);
                allocator.freeRaw(resized);
                allocator.freeRaw(calloc);
                long aligned = allocator.mallocAlignedRaw(16, 64);
                allocator.freeAlignedRaw(aligned);
                ByteBuffer zeroed = allocator.calloc(2, 32);
                allocator.freeBuffer(zeroed);
                ByteBuffer alignedBuffer = allocator.mallocAligned(64, 16);
                allocator.address(alignedBuffer);
                allocator.free(alignedBuffer);
                return null;
            }
        );
    }

    private static void exerciseAllocatorGuardHooks(JVMAsyncPlatform platform) {
        safeRun(
            "allocator-guard-hooks",
            () -> {
                try {
                    java.util.function.LongSupplier zeroSupplier = () -> 0L;
                    java.util.function.LongSupplier nowSupplier = System::currentTimeMillis;
                    Runnable noOp = () -> {};
                    JVMNGEAllocatorGuard.setTestHooks(zeroSupplier, nowSupplier, noOp);
                } catch (Throwable ignored) {}
                try {
                    JVMNGEAllocatorGuard.resetStateForTests();
                } catch (Throwable ignored) {}
                try {
                    JVMNGEAllocatorGuard.getSoftBudgetForTests();
                } catch (Throwable ignored) {}
                return null;
            }
        );
    }

    private static void exerciseAsyncAndTasks(JVMAsyncPlatform platform) {
        AsyncExecutor executor = platform.newAsyncExecutor("reach-all");
        try {
            safeRun("promisify", () -> await(platform.promisify((res, rej) -> res.accept("ok"), executor)));
            safeRun("wrap-promise", () -> await(platform.wrapPromise((res, rej) -> res.accept(123))));
            safeRun("executor-run", () -> await(executor.run(() -> "v")));
            safeRun("executor-run-later", () -> await(executor.runLater(() -> "later", 1, TimeUnit.MILLISECONDS)));
            safeRun(
                "async-task-combinators",
                () -> {
                    AsyncTask<String> task = platform.wrapPromise((res, rej) -> res.accept("start"));
                    AsyncTask<Integer> mapped = task.then(String::length);
                    AsyncTask<String> composed = mapped.compose(length ->
                        platform.wrapPromise((res, rej) -> res.accept("mapped-" + length))
                    );
                    AsyncTask<String> observed = composed.catchException(error -> {});
                    observed.observeCompletion(value -> {}, error -> {});
                    return await(observed);
                }
            );
            safeRun(
                "sign-verify-async",
                () -> {
                    byte[] sk = platform.generatePrivateKey();
                    byte[] pk = platform.genPubKey(sk);
                    byte[] msg = "async".getBytes(StandardCharsets.UTF_8);
                    String msgHex = NGEUtils.bytesToHex(msg);
                    String sig = await(platform.schnorrSignAsync(msgHex, sk));
                    return await(platform.schnorrVerifyAsync(msgHex, sig, pk));
                }
            );
            safeRun(
                "new-concurrent-queue",
                () -> {
                    Queue<String> q = platform.newConcurrentQueue(String.class);
                    q.offer("x");
                    return q.poll();
                }
            );
            safeRun(
                "register-finalizer",
                () -> {
                    Runnable cancel = platform.registerFinalizer(new Object(), () -> {});
                    cancel.run();
                    return null;
                }
            );
            safeRun(
                "register-before-shutdown",
                () -> {
                    Runnable unregister = platform.registerBeforeShutdown(() -> {});
                    unregister.run();
                    return null;
                }
            );
            safeRun(
                "executor-selection",
                () -> {
                    platform.getExecutor("reach-all", false, -1, -1).execute(() -> {});
                    platform.getExecutor("reach-all-compute", true, 1, 2).execute(() -> {});
                    return null;
                }
            );
        } finally {
            safeRun(
                "executor-close",
                () -> {
                    executor.close();
                    return null;
                }
            );
        }
    }

    private static void exerciseStorage(JVMAsyncPlatform platform) {
        safeRun(
            "filesystem-vstore",
            () -> {
                Path tmp = Files.createTempDirectory("nge-reachall");
                FileSystemVStore backend = new FileSystemVStore(tmp);
                await(backend.write("a.txt")).write("hello".getBytes(StandardCharsets.UTF_8));
                await(backend.read("a.txt")).close();
                await(backend.exists("a.txt"));
                await(backend.listAll());
                await(backend.delete("a.txt"));
                return null;
            }
        );

        safeRun(
            "platform-vstore",
            () -> {
                VStore store = platform.getCacheStore("nge-reachall", "cache");
                await(store.writeFully("b.txt", "data".getBytes(StandardCharsets.UTF_8)));
                await(store.readFully("b.txt"));
                await(store.exists("b.txt"));
                await(store.listAll());
                await(store.delete("b.txt"));
                return null;
            }
        );
        safeRun(
            "platform-data-store",
            () -> {
                VStore store = platform.getDataStore("nge-reachall", "data");
                await(store.writeFully("data.txt", "data".getBytes(StandardCharsets.UTF_8)));
                await(store.readFully("data.txt"));
                await(store.exists("data.txt"));
                await(store.listAll());
                await(store.delete("data.txt"));
                return null;
            }
        );

        safeRun(
            "filesystem-createIfAbsent",
            () -> {
                Path tmp = Files.createTempDirectory("nge-reachall-createifabsent");
                FileSystemVStore backend = new FileSystemVStore(tmp);
                // createIfAbsent should create the file atomically and return true on first create
                try {
                    Boolean created = await(backend.createIfAbsent("c.txt", "initial".getBytes(StandardCharsets.UTF_8)));
                    Boolean duplicate = await(backend.createIfAbsent("c.txt", "other".getBytes(StandardCharsets.UTF_8)));
                    if (!Boolean.TRUE.equals(created) || !Boolean.FALSE.equals(duplicate)) {
                        throw new IllegalStateException("Unexpected createIfAbsent result");
                    }
                } catch (Throwable ignored) {}

                // ensure we can read what was written
                try {
                    java.io.InputStream is = await(backend.read("c.txt"));
                    if (is != null) {
                        is.close();
                    }
                } catch (Throwable ignored) {}

                // Test SafeFileOutputStream via write -> close path
                try {
                    java.io.OutputStream os = await(backend.write("d.txt"));
                    if (os != null) {
                        os.write("hello-d".getBytes(StandardCharsets.UTF_8));
                        os.close();
                        // exercise idempotent close
                        try { os.close(); } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}

                // Exercise publishIfAbsent competing-link path by injecting a linkPublisher that simulates a competing create
                try {
                    java.nio.file.Path tmp2 = Files.createTempDirectory("nge-reachall-compete");
                    FileSystemVStore competing = new FileSystemVStore(tmp2, (target, completeTemporary) -> {
                        throw new java.nio.file.FileAlreadyExistsException(target.toString());
                    }, parent -> {
                        if (java.nio.file.Files.getFileStore(parent).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
                            try (java.nio.channels.FileChannel directory = java.nio.channels.FileChannel.open(parent, java.nio.file.StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                                directory.force(true);
                            }
                        }
                    });
                    try {
                        await(competing.createIfAbsent("e.txt", "value".getBytes(StandardCharsets.UTF_8)));
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}

                try {
                    await(backend.listAll());
                    await(backend.delete("c.txt"));
                    await(backend.delete("d.txt"));
                } catch (Throwable ignored) {}

                return null;
            }
        );
    }

    private static void exerciseTransports(JVMAsyncPlatform platform) {
        safeRun(
            "stun-local-binding",
            () -> {
                try (
                    java.net.DatagramSocket socket = new java.net.DatagramSocket(
                        new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0)
                    )
                ) {
                    socket.setSoTimeout(3000);
                    Thread responder = new Thread(() -> {
                        try {
                            byte[] requestBytes = new byte[2048];
                            java.net.DatagramPacket request = new java.net.DatagramPacket(requestBytes, requestBytes.length);
                            socket.receive(request);
                            byte[] response = java.util.Arrays.copyOf(request.getData(), request.getLength());
                            ByteBuffer message = ByteBuffer.wrap(response);
                            message.putShort(0, (short) 0x0101);
                            message.putShort(2, (short) 12);
                            message.putShort(20, (short) 0x0020);
                            message.putShort(22, (short) 8);
                            response[25] = 1;
                            message.putShort(26, (short) (12345 ^ 0x2112));
                            message.putInt(28, 0x7f000001 ^ 0x2112a442);
                            socket.send(
                                new java.net.DatagramPacket(response, response.length, request.getSocketAddress())
                            );
                        } catch (Throwable ignored) {}
                    }, "nge-reachall-stun-server");
                    responder.setDaemon(true);
                    responder.start();
                    return STUNChecker.check("127.0.0.1:" + socket.getLocalPort());
                }
            }
        );

        safeRun(
            "websocket-transport",
            () -> {
                WebsocketTransport ws = platform.newTransport();
                // Basic connected state check
                ws.isConnected();

                // If we have the JVM implementation, inject a mock java.net.http.WebSocket to exercise send/receive code paths
                try {
                    if (ws instanceof JVMWebsocketTransport) {
                        JVMWebsocketTransport jws = (JVMWebsocketTransport) ws;

                        java.net.http.WebSocket mock = new java.net.http.WebSocket() {
                            @Override
                            public java.util.concurrent.CompletableFuture<java.net.http.WebSocket> sendText(
                                CharSequence data,
                                boolean last
                            ) {
                                return java.util.concurrent.CompletableFuture.completedFuture(this);
                            }

                            @Override
                            public java.util.concurrent.CompletableFuture<java.net.http.WebSocket> sendBinary(
                                java.nio.ByteBuffer data,
                                boolean last
                            ) {
                                return java.util.concurrent.CompletableFuture.completedFuture(this);
                            }

                            @Override
                            public java.util.concurrent.CompletableFuture<java.net.http.WebSocket> sendPing(
                                java.nio.ByteBuffer message
                            ) {
                                return java.util.concurrent.CompletableFuture.completedFuture(this);
                            }

                            @Override
                            public java.util.concurrent.CompletableFuture<java.net.http.WebSocket> sendPong(
                                java.nio.ByteBuffer message
                            ) {
                                return java.util.concurrent.CompletableFuture.completedFuture(this);
                            }

                            @Override
                            public java.util.concurrent.CompletableFuture<java.net.http.WebSocket> sendClose(
                                int statusCode,
                                String reason
                            ) {
                                return java.util.concurrent.CompletableFuture.completedFuture(this);
                            }

                            @Override
                            public void request(long n) {}

                            @Override
                            public String getSubprotocol() {
                                return null;
                            }

                            @Override
                            public boolean isInputClosed() {
                                return false;
                            }

                            @Override
                            public boolean isOutputClosed() {
                                return false;
                            }

                            @Override
                            public void abort() {}
                        };

                        jws = JVMWebsocketTransportLifecycleTest.connectedTransport(mock);
                        ws = jws;
                        jws.setMaxMessageSize(16_384);
                        jws.addListener(new org.ngengine.platform.transport.WebsocketTransportListener() {
                            @Override public void onConnectionOpen() {}
                            @Override public void onConnectionMessage(String message) {}
                            @Override public void onConnectionBinaryMessage(ByteBuffer message) {}
                            @Override public void onConnectionClosedByClient(String reason) {}
                            @Override public void onConnectionClosedByServer(String reason) {}
                            @Override public void onConnectionError(Throwable error) {}
                        });
                        final JVMWebsocketTransport connectedTransport = jws;

                        // Trigger lifecycle callbacks directly
                        try {
                            jws.onText(mock, "reach-all-hello", true);
                            jws.onBinary(mock, java.nio.ByteBuffer.wrap(new byte[] { 1, 2, 3 }), true);

                            // Also exercise ping/pong hooks
                            try {
                                jws.onPing(mock, java.nio.ByteBuffer.wrap(new byte[] { 9 }));
                            } catch (Throwable ignored) {}
                            try {
                                jws.onPong(mock, java.nio.ByteBuffer.wrap(new byte[] { 8 }));
                            } catch (Throwable ignored) {}

                            // Send small message
                            await(ws.send("hello"));

                            // Send a large text message to exercise chunking path
                            StringBuilder big = new StringBuilder();
                            for (int i = 0; i < 70_000; i++) big.append('x');
                            await(ws.send(big.toString()));

                            // Send a large binary message to exercise binary chunking and ensureBinaryCapacity
                            java.nio.ByteBuffer bigBuf = java.nio.ByteBuffer.allocate(70_000);
                            for (int i = 0; i < 70_000; i++) bigBuf.put((byte) (i & 0xFF));
                            bigBuf.flip();
                            await(ws.sendBinary(bigBuf));
                        } catch (Throwable ignored) {}

                        // Reflectively touch private fields and methods of JVMWebsocketTransport to force metadata
                        try {
                            safeRun(
                                "ws-reflect-fields",
                                () -> {
                                    try {
                                        Class<?> wcls = JVMWebsocketTransport.class;
                                        java.lang.reflect.Field f1 = wcls.getDeclaredField("messageBuffer");
                                        f1.setAccessible(true);
                                        Object mb = f1.get(connectedTransport);
                                        java.lang.reflect.Field f2 = wcls.getDeclaredField("binaryBuffer");
                                        f2.setAccessible(true);
                                        Object bb = f2.get(connectedTransport);
                                        java.lang.reflect.Field f3 = wcls.getDeclaredField("openWebSocket");
                                        f3.setAccessible(true);
                                        f3.get(connectedTransport);
                                        try {
                                            java.lang.reflect.Method m = wcls.getDeclaredMethod(
                                                "ensureBinaryCapacity",
                                                int.class
                                            );
                                            m.setAccessible(true);
                                            try {
                                                m.invoke(connectedTransport, 1024);
                                            } catch (Throwable ignored2) {}
                                        } catch (Throwable ignored2) {}
                                    } catch (Throwable ignored2) {}
                                    return null;
                                }
                            );
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}

                safeRun("websocket-local-roundtrip", () -> {
                    JVMReachAllWebSocketHarness.run(platform);
                    return null;
                });

                // Close gracefully (best-effort)
                try {
                    await(ws.close("reach-all-close"));
                } catch (Throwable ignored) {}

                return null;
            }
        );

        safeRun(
            "rtc-transport",
            () -> {
                if (!INCLUDE_NATIVE_RTC) {
                    touchClassReflection(
                        Class.forName(
                            "org.ngengine.platform.jvm.JVMRTCTransport",
                            false,
                            Thread.currentThread().getContextClassLoader()
                        )
                    );
                    return null;
                }

                Duration p2pAttemptTimeout = Duration.ofSeconds(2);
                Collection<String> stun = new ArrayList<>();
                RTCTransport rtc = platform.newRTCTransport(p2pAttemptTimeout, "reach-all-conn", stun);
                rtc.getName();
                rtc.isConnected();

                // Best-effort: try to exercise internal allocator hook and data-channel APIs when possible.
                try {
                    Class<?> rtcClass = rtc.getClass();
                    // call private static configureLibDataChannelAllocatorIfRequested()
                    try {
                        java.lang.reflect.Method conf = rtcClass.getDeclaredMethod(
                            "configureLibDataChannelAllocatorIfRequested"
                        );
                        conf.setAccessible(true);
                        conf.invoke(null);
                    } catch (NoSuchMethodException ignored) {}

                    // try to add a listener and call addRemoteIceCandidates with empty list
                    try {
                        rtc.addListener(
                            new org.ngengine.platform.transport.RTCTransportListener() {
                                @Override
                                public void onLocalRTCIceCandidate(
                                    org.ngengine.platform.transport.RTCTransportIceCandidate candidate
                                ) {}

                                @Override
                                public void onRTCBinaryMessage(
                                    org.ngengine.platform.transport.RTCDataChannel channel,
                                    java.nio.ByteBuffer msg
                                ) {}

                                @Override
                                public void onRTCChannelError(
                                    org.ngengine.platform.transport.RTCDataChannel channel,
                                    Throwable e
                                ) {}

                                @Override
                                public void onRTCChannelReady(org.ngengine.platform.transport.RTCDataChannel channel) {}

                                @Override
                                public void onRTCBufferedAmountLow(org.ngengine.platform.transport.RTCDataChannel channel) {}

                                @Override
                                public void onRTCChannelClosed(org.ngengine.platform.transport.RTCDataChannel channel) {}

                                @Override
                                public void onRTCDisconnected(String reason) {}

                                @Override
                                public void onRTCConnected() {}
                            }
                        );
                    } catch (Throwable ignored) {}

                    try {
                        rtc.addRemoteIceCandidates(new ArrayList<>());
                    } catch (Throwable ignored) {}

                    // Try to create a data channel as best-effort initiator path.
                    try {
                        // call listen() to become initiator then create a channel
                        rtc.listen();
                        org.ngengine.platform.AsyncTask<org.ngengine.platform.transport.RTCDataChannel> chTask =
                            rtc.createDataChannel("reach-all", null, true, true, -1, null);
                        try {
                            org.ngengine.platform.transport.RTCDataChannel ch = chTask.await();
                            if (ch != null) {
                                // write a small message (best-effort)
                                try {
                                    ch.write(java.nio.ByteBuffer.wrap(new byte[] { 1, 2, 3 }));
                                } catch (Throwable ignored) {}
                                try {
                                    ch.close();
                                } catch (Throwable ignored) {}
                            }
                        } catch (Throwable ignored) {}
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}

                rtc.close();
                return null;
            }
        );

        // If native libdatachannel is available, attempt an in-process RTC pair to exercise signaling and data channels end-to-end.
        safeRun(
            "rtc-local-pair",
            () -> {
                if (!INCLUDE_NATIVE_RTC) {
                    return null;
                }

                try {
                    Duration p2pAttemptTimeout2 = Duration.ofSeconds(5);
                    Collection<String> stun2 = new ArrayList<>();

                    RTCTransport a = platform.newRTCTransport(p2pAttemptTimeout2, "reach-a", stun2);
                    RTCTransport b = platform.newRTCTransport(p2pAttemptTimeout2, "reach-b", stun2);

                    final java.util.concurrent.atomic.AtomicBoolean gotMessage = new java.util.concurrent.atomic.AtomicBoolean(
                        false
                    );

                    b.addListener(
                        new org.ngengine.platform.transport.RTCTransportListener() {
                            @Override
                            public void onLocalRTCIceCandidate(
                                org.ngengine.platform.transport.RTCTransportIceCandidate candidate
                            ) {}

                            @Override
                            public void onRTCBinaryMessage(
                                org.ngengine.platform.transport.RTCDataChannel channel,
                                java.nio.ByteBuffer msg
                            ) {
                                gotMessage.set(true);
                            }

                            @Override
                            public void onRTCChannelError(
                                org.ngengine.platform.transport.RTCDataChannel channel,
                                Throwable e
                            ) {}

                            @Override
                            public void onRTCChannelReady(org.ngengine.platform.transport.RTCDataChannel channel) {}

                            @Override
                            public void onRTCBufferedAmountLow(org.ngengine.platform.transport.RTCDataChannel channel) {}

                            @Override
                            public void onRTCChannelClosed(org.ngengine.platform.transport.RTCDataChannel channel) {}

                            @Override
                            public void onRTCDisconnected(String reason) {}

                            @Override
                            public void onRTCConnected() {}
                        }
                    );

                    try {
                        // a listens -> offer
                        org.ngengine.platform.AsyncTask<String> offerTask = a.listen();
                        String offer = offerTask.await();

                        // b connects with offer -> returns answer
                        org.ngengine.platform.AsyncTask<String> answerTask = b.connect(offer);
                        String answer = answerTask.await();

                        // a connects with answer
                        a.connect(answer);

                        // create data channels on both sides
                        org.ngengine.platform.AsyncTask<org.ngengine.platform.transport.RTCDataChannel> chA =
                            a.createDataChannel("reach-all", null, true, true, -1, null);
                        org.ngengine.platform.AsyncTask<org.ngengine.platform.transport.RTCDataChannel> chB =
                            b.createDataChannel("reach-all", null, true, true, -1, null);

                        org.ngengine.platform.transport.RTCDataChannel ca = chA.await();
                        org.ngengine.platform.transport.RTCDataChannel cb = chB.await();

                        if (ca != null && cb != null) {
                            try {
                                ca.write(java.nio.ByteBuffer.wrap(new byte[] { 9, 9, 9 }));
                            } catch (Throwable ignored) {}

                            // give some time for message delivery (best-effort)
                            try {
                                Thread.sleep(200);
                            } catch (InterruptedException ignored) {}
                        }
                    } catch (Throwable ignored) {}

                    a.close();
                    b.close();
                } catch (Throwable ignored) {}

                return null;
            }
        );
    }

    private static void exerciseHttpRequests(JVMAsyncPlatform platform) {
        safeRun(
            "http-local-server",
            () -> {
                final java.net.ServerSocket server = new java.net.ServerSocket(0);
                server.setSoTimeout(5000);
                Thread t = new Thread(() -> {
                    try {
                        for (int i = 0; i < 6; i++) {
                            try (java.net.Socket s = server.accept()) {
                                s.setSoTimeout(5000);
                                java.io.InputStream input = s.getInputStream();
                                String requestLine = readHttpLine(input);
                                String line;
                                int contentLength = 0;
                                while ((line = readHttpLine(input)) != null && !line.isEmpty()) {
                                    int separator = line.indexOf(':');
                                    if (
                                        separator > 0 &&
                                        "content-length".equalsIgnoreCase(line.substring(0, separator).trim())
                                    ) {
                                        contentLength = Integer.parseInt(line.substring(separator + 1).trim());
                                    }
                                }
                                input.readNBytes(contentLength);
                                java.io.OutputStream os = s.getOutputStream();
                                if (requestLine != null && requestLine.startsWith("GET /redirect ")) {
                                    os.write(
                                        "HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                            .getBytes(StandardCharsets.US_ASCII)
                                    );
                                } else {
                                    byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                                    os.write(
                                        (
                                            "HTTP/1.1 200 OK\r\nContent-Length: " +
                                            body.length +
                                            "\r\nConnection: close\r\n\r\n"
                                        ).getBytes(StandardCharsets.US_ASCII)
                                    );
                                    os.write(body);
                                }
                                os.flush();
                            }
                        }
                    } catch (Throwable ignored) {} finally {
                        try {
                            server.close();
                        } catch (Throwable ignored) {}
                    }
                });
                t.setDaemon(true);
                t.start();
                int port = server.getLocalPort();
                try {
                    await(
                        platform.httpRequest(
                            "GET",
                            "http://127.0.0.1:" + port + "/",
                            (byte[]) null,
                            Duration.ofSeconds(5),
                            Map.of("X-Reach-All", "yes", "Connection", "ignored")
                        )
                    );
                } catch (Throwable ignored) {}
                try {
                    await(
                        platform.httpRequestStream("GET", "http://127.0.0.1:" + port + "/", null, Duration.ofSeconds(5), null)
                    )
                        .body()
                        .close();
                } catch (Throwable ignored) {}
                try {
                    await(
                        platform.httpRequest(
                            "POST",
                            "http://127.0.0.1:" + port + "/bytes",
                            "request-body".getBytes(StandardCharsets.UTF_8),
                            Duration.ofSeconds(5),
                            Map.of("Content-Type", "text/plain")
                        )
                    );
                } catch (Throwable ignored) {}
                try {
                    await(
                        platform.httpRequest(
                            "POST",
                            "http://127.0.0.1:" + port + "/buffer",
                            ByteBuffer.wrap("buffer-body".getBytes(StandardCharsets.UTF_8)),
                            Duration.ofSeconds(5),
                            Map.of("Content-Type", "text/plain")
                        )
                    );
                } catch (Throwable ignored) {}
                try {
                    await(
                        platform.httpRequest("GET", "http://127.0.0.1:" + port + "/redirect", Duration.ofSeconds(5), null)
                    );
                } catch (Throwable ignored) {}
                server.close();
                t.join(1000);
                return null;
            }
        );
    }

    private static String readHttpLine(java.io.InputStream input) throws java.io.IOException {
        java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        int next;
        while ((next = input.read()) != -1) {
            if (next == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, length, StandardCharsets.US_ASCII);
            }
            line.write(next);
        }
        return null;
    }

    private static void exerciseClipboardAndBrowser(JVMAsyncPlatform platform) {
        safeRun(
            "clipboard-browser",
            () -> {
                try {
                    platform.setClipboardContent("reach-all-clipboard");
                } catch (Throwable ignored) {}
                try {
                    await(platform.getClipboardContent());
                } catch (Throwable ignored) {}
                try {
                    platform.openInWebBrowser("https://example.com/");
                } catch (Throwable ignored) {}
                try {
                    platform.openInWebBrowser("javascript:alert(1)");
                } catch (Throwable ignored) {}
                return null;
            }
        );
    }

    private static void exerciseUtilityClasses(JVMAsyncPlatform platform) {
        safeRun(
            "util",
            () -> {
                Util.bytesFromInt(42);
                Util.bytesFromBigInteger(BigInteger.TEN);
                Util.bigIntFromBytes(new byte[] { 1, 2, 3 });
                Util.bigIntFromBytes(new byte[] { 1, 2, 3, 4 }, 1, 2);
                Util.xor(new byte[] { 1, 2 }, new byte[] { 3, 4 }, null);
                Util.hchacha20(new byte[32], new byte[16]);
                Util.getSystemCachePath("nge-reachall");
                Util.getSystemDataPath("nge-reachall");
                Path safeBase = Files.createTempDirectory("nge-reachall-safe-path");
                Path nested = Util.safePath(safeBase, "nested/file.txt", true);
                Files.writeString(nested, "safe", StandardCharsets.UTF_8);
                Util.safePath(safeBase, "nested/file.txt", false);
                try {
                    Util.safePath(safeBase, "../escape.txt", true);
                } catch (java.io.IOException | IllegalArgumentException expected) {}
                Files.deleteIfExists(nested);
                Files.deleteIfExists(nested.getParent());
                Files.deleteIfExists(safeBase);
                return null;
            }
        );

        safeRun(
            "point",
            () -> {
                Point g = Point.getG();
                Point.add(g, g);
                Point.mul(g, BigInteger.valueOf(2));
                Point.bytesFromPoint(g);
                Point.liftX(g.toBytes());
                Point.schnorrVerify(BigInteger.ONE, g, BigInteger.ONE);
                Point.infinityPoint().isInfinite();
                g.withEvenY();
                Point.isSquare(g.getY());
                g.hasSquareY();
                g.equals(Point.getG());
                g.hashCode();
                return null;
            }
        );

        safeRun(
            "schnorr",
            () -> {
                byte[] msg = "reach".getBytes(StandardCharsets.UTF_8);
                byte[] sk = platform.generatePrivateKey();
                byte[] pk = Schnorr.genPubKey(sk);
                byte[] sig = Schnorr.sign(msg, sk, new byte[32]);
                Schnorr.preparePublicPoint(sk);
                Schnorr.newKeyPairGenerator();
                Schnorr.generatePrivateKey(JVMAsyncPlatform.newSecureRandom());
                return Schnorr.verify(msg, pk, sig);
            }
        );

        safeRun(
            "clipboard",
            () -> {
                try {
                    NGEUtils.getPlatform().setClipboardContent("nge-reachall");
                } catch (Throwable ignored) {}
                try {
                    // best-effort retrieve
                    await(NGEUtils.getPlatform().getClipboardContent());
                } catch (Throwable ignored) {}
                return null;
            }
        );

        safeRun(
            "open-browser",
            () -> {
                try {
                    NGEUtils.getPlatform().openInWebBrowser("http://127.0.0.1/");
                } catch (Throwable ignored) {}
                return null;
            }
        );
    }

    private static void exerciseReflectionSurface() {
        List<String> classNames = List.of(
            "org.ngengine.platform.jvm.JVMAsyncPlatform",
            "org.ngengine.platform.jvm.JVMNGEAllocator",
            "org.ngengine.platform.jvm.JVMNGEAllocatorGuard",
            "org.ngengine.platform.jvm.JVMRTCTransport",
            "org.ngengine.platform.jvm.JVMWebsocketTransport",
            "org.ngengine.platform.jvm.FileSystemVStore",
            "org.ngengine.platform.jvm.Point",
            "org.ngengine.platform.jvm.Schnorr",
            "org.ngengine.platform.jvm.Util"
        );

        for (String className : classNames) {
            safeRun(
                "reflect-" + className,
                () -> {
                    Class<?> clazz = Class.forName(className, false, Thread.currentThread().getContextClassLoader());
                    touchClassReflection(clazz);
                    for (Class<?> nested : clazz.getDeclaredClasses()) {
                        touchClassReflection(nested);
                    }
                    return null;
                }
            );
        }
    }

    private static void exerciseDirectReflectionInvocations(JVMAsyncPlatform platform) {
        // Make explicit reflective calls to constructors and methods to force metadata generation
        safeRun(
            "reflect-invoke-filesystemvstore",
            () -> {
                try {
                    Class<?> fsClass = Class.forName("org.ngengine.platform.jvm.FileSystemVStore");
                    java.lang.reflect.Constructor<?> ctor = fsClass.getDeclaredConstructor(java.nio.file.Path.class);
                    ctor.setAccessible(true);
                    java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("nge-reachall");
                    Object fs = ctor.newInstance(tmp);
                    java.lang.reflect.Method writeMeth = fsClass.getDeclaredMethod("write", java.lang.String.class);
                    writeMeth.setAccessible(true);
                    Object writeTask = writeMeth.invoke(fs, "reflect.txt");
                    // try calling common VStore methods via reflection
                    java.lang.reflect.Method readMeth = fsClass.getDeclaredMethod("read", java.lang.String.class);
                    readMeth.setAccessible(true);
                    readMeth.invoke(fs, "reflect.txt");
                    java.lang.reflect.Method listMeth = fsClass.getDeclaredMethod("listAll");
                    listMeth.setAccessible(true);
                    listMeth.invoke(fs);

                    // If write returned an AsyncTask, await and close the stream where possible
                    try {
                        if (writeTask != null) {
                            java.lang.reflect.Method await = writeTask.getClass().getMethod("await");
                            Object os = await.invoke(writeTask);
                            if (os instanceof java.io.OutputStream) {
                                try {
                                    ((java.io.OutputStream) os).write("x".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                    ((java.io.OutputStream) os).close();
                                } catch (Throwable ignored) {}
                            }
                        }
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
                return null;
            }
        );

        safeRun(
            "reflect-invoke-allocator",
            () -> {
                try {
                    Class<?> allocClass = Class.forName("org.ngengine.platform.jvm.JVMNGEAllocator");
                    Object allocInstance = allocClass.getDeclaredConstructor().newInstance();
                    java.lang.reflect.Method malloc = allocClass.getDeclaredMethod("malloc", int.class);
                    malloc.setAccessible(true);
                    Object buf = malloc.invoke(allocInstance, 32);
                    java.lang.reflect.Method realloc = allocClass.getDeclaredMethod(
                        "realloc",
                        java.nio.ByteBuffer.class,
                        int.class
                    );
                    realloc.setAccessible(true);
                    Object resized = realloc.invoke(allocInstance, buf, 64);
                    java.lang.reflect.Method free = allocClass.getDeclaredMethod("free", java.nio.ByteBuffer.class);
                    free.setAccessible(true);
                    free.invoke(allocInstance, resized != null ? resized : buf);
                } catch (Throwable ignored) {}
                return null;
            }
        );

        safeRun(
            "reflect-invoke-guard",
            () -> {
                try {
                    Class<?> guard = Class.forName("org.ngengine.platform.jvm.JVMNGEAllocatorGuard");
                    java.lang.reflect.Method before = guard.getDeclaredMethod("beforeAlloc", long.class);
                    before.setAccessible(true);
                    before.invoke(null, 128L);
                    java.lang.reflect.Method notify = guard.getDeclaredMethod("notifyGC");
                    notify.setAccessible(true);
                    notify.invoke(null);
                } catch (Throwable ignored) {}
                return null;
            }
        );

        safeRun(
            "reflect-invoke-util-point-schnorr",
            () -> {
                try {
                    Class<?> util = Class.forName("org.ngengine.platform.jvm.Util");
                    java.lang.reflect.Method getCache = util.getDeclaredMethod("getSystemCachePath", String.class);
                    getCache.setAccessible(true);
                    getCache.invoke(null, "nge-reachall");

                    Class<?> point = Class.forName("org.ngengine.platform.jvm.Point");
                    java.lang.reflect.Method getG = point.getDeclaredMethod("getG");
                    getG.setAccessible(true);
                    Object g = getG.invoke(null);
                    java.lang.reflect.Method bytesFrom = point.getDeclaredMethod("bytesFromPoint", point);
                    bytesFrom.setAccessible(true);
                    bytesFrom.invoke(null, g);

                    java.lang.reflect.Method addMeth = point.getDeclaredMethod("add", point, point);
                    addMeth.setAccessible(true);
                    addMeth.invoke(null, g, g);

                    Class<?> schnorr = Class.forName("org.ngengine.platform.jvm.Schnorr");
                    java.lang.reflect.Method genPk = schnorr.getDeclaredMethod("genPubKey", byte[].class);
                    genPk.setAccessible(true);
                    genPk.invoke(null, new Object[] { platform.generatePrivateKey() });
                } catch (Throwable ignored) {}
                return null;
            }
        );
    }

    private static void exerciseDirectInvocations(JVMAsyncPlatform platform) {
        safeRun(
            "direct-invoke-filesystemvstore",
            () -> {
                try {
                    java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("nge-reachall");
                    FileSystemVStore fs = new FileSystemVStore(tmp);
                    org.ngengine.platform.AsyncTask<java.io.OutputStream> outTask = fs.write("direct.txt");
                    try {
                        java.io.OutputStream os = outTask.await();
                        try {
                            os.write("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            os.close();
                        } catch (Throwable ignored) {}
                    } catch (Throwable ignored) {}
                    fs.exists("direct.txt");
                    fs.listAll();
                    fs.delete("direct.txt");
                } catch (Throwable ignored) {}
                return null;
            }
        );

        safeRun(
            "direct-invoke-allocator",
            () -> {
                try {
                    JVMNGEAllocator alloc = new JVMNGEAllocator();
                    java.nio.ByteBuffer b = alloc.malloc(64);
                    java.nio.ByteBuffer r = alloc.realloc(b, 128);
                    alloc.free(r != null ? r : b);
                    alloc.mallocAligned(32, 16);
                    alloc.address(b);
                } catch (Throwable ignored) {}
                return null;
            }
        );

        safeRun(
            "direct-invoke-guard",
            () -> {
                try {
                    JVMNGEAllocatorGuard.beforeAlloc(256);
                    JVMNGEAllocatorGuard.notifyGC();
                } catch (Throwable ignored) {}
                return null;
            }
        );

        safeRun(
            "direct-invoke-util-point-schnorr",
            () -> {
                try {
                    Util.bytesFromInt(12345);
                    Util.bytesFromBigInteger(java.math.BigInteger.valueOf(42));
                    Util.bigIntFromBytes(new byte[] { 1, 2, 3 });
                    Util.hchacha20(new byte[32], new byte[16]);

                    Point g = Point.getG();
                    Point.add(g, g);
                    Point.mul(g, java.math.BigInteger.valueOf(3));
                    Point.bytesFromPoint(g);
                    Point.liftX(g.toBytes());

                    byte[] sk = platform.generatePrivateKey();
                    byte[] pk = Schnorr.genPubKey(sk);
                    Schnorr.sign("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8), sk, new byte[32]);
                } catch (Throwable ignored) {}
                return null;
            }
        );
    }

    private static void exerciseNetworkSecurity(JVMAsyncPlatform platform) {
        safeRun(
            "network-security",
            () -> {
                try {
                    // Basic URI validation paths
                    try {
                        JVMNetworkSecurity.safeHttpUri("http://127.0.0.1:80/");
                    } catch (Throwable ignored) {}
                    try {
                        JVMNetworkSecurity.safeWebSocketUri("ws://127.0.0.1:80/");
                    } catch (Throwable ignored) {}
                    try {
                        JVMNetworkSecurity.safeWebSocketUri("https://example.com/");
                    } catch (Throwable ignored) {}
                    try {
                        java.net.URI u = new java.net.URI("http://127.0.0.1/");
                        JVMNetworkSecurity.safeRedirectUri(u, "/redirect");
                    } catch (Throwable ignored) {}

                    // Address classification helpers
                    try {
                        java.net.InetAddress a = java.net.InetAddress.getByName("127.0.0.1");
                        JVMNetworkSecurity.isPrivateOrLocalAddress(a);
                        JVMNetworkSecurity.isPrivateOrLocalAddress(java.net.InetAddress.getByName("fc00::1"));
                        platform.isLoopbackAddress(URI.create("http://10.0.0.1/"));
                    } catch (Throwable ignored) {}

                    // Reflectively touch private helpers to force metadata
                    try {
                        Class<?> cls = JVMNetworkSecurity.class;
                        java.lang.reflect.Method m1 = cls.getDeclaredMethod(
                            "isPrivateNetworkAddress",
                            java.net.InetAddress.class
                        );
                        m1.setAccessible(true);
                        m1.invoke(null, java.net.InetAddress.getByName("127.0.0.1"));
                    } catch (Throwable ignored) {}
                    try {
                        Class<?> cls = JVMNetworkSecurity.class;
                        java.lang.reflect.Method m2 = cls.getDeclaredMethod("isLoopbackOrAnyLocal", java.net.InetAddress.class);
                        m2.setAccessible(true);
                        m2.invoke(null, java.net.InetAddress.getByName("127.0.0.1"));
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
                return null;
            }
        );
    }

    private static void touchClassReflection(Class<?> clazz) {
        try {
            clazz.getDeclaredConstructors();
            clazz.getDeclaredMethods();
            clazz.getDeclaredFields();
            clazz.getDeclaredClasses();
            clazz.getMethods();
            clazz.getFields();
            clazz.getConstructors();
        } catch (Throwable ignored) {}
    }

    private static <T> T await(AsyncTask<T> task) throws Exception {
        return task.await();
    }

    private static <T> T safeRun(String label, ThrowingSupplier<T> supplier) {
        try {
            return supplier.get();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    private static final class ReachDto {

        String name;
    }
}
