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
package org.ngengine.platform;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.platform.secp256k1.Secp256k1RecoverableSignature;
import org.ngengine.platform.transport.NGEHttpResponse;
import org.ngengine.platform.transport.NGEHttpResponseStream;
import org.ngengine.platform.transport.RTCTransport;
import org.ngengine.platform.transport.WebsocketTransport;

public abstract class NGEPlatform {

    private static volatile BrowserInterceptor browserInterceptor;
    private static volatile VStoreInterceptor storeInterceptor;
    private static volatile NGEPlatform platform;
    private static final Logger logger = Logger.getLogger(NGEPlatform.class.getName());
    private static final MemoryLimits DEFAULT_MEMORY_LIMITS = new MemoryLimits();
    private final Map<String, WorkerQueue> workerPools = new HashMap<>();
    private boolean workerPoolsClosed;

    public static synchronized void set(NGEPlatform platform) {
        if (NGEPlatform.platform != null) throw new IllegalStateException("Platform already set");
        NGEPlatform.platform = platform;
    }

    public static boolean isSet() {
        return platform != null;
    }

    public static NGEPlatform get() {
        if (NGEPlatform.platform == null) { // DCL
            synchronized (NGEPlatform.class) {
                if (NGEPlatform.platform == null) {
                    logger.info("Platform not set, using default JVM platform.");
                    String defaultPlatformClass = "org.ngengine.platform.jvm.JVMAsyncPlatform";
                    try {
                        Class<?> clazz = Class.forName(defaultPlatformClass);
                        NGEPlatform.platform = (NGEPlatform) clazz.getDeclaredConstructor().newInstance();
                    } catch (Exception e) {
                        throw new RuntimeException("Failed to load default platform: " + defaultPlatformClass, e);
                    }
                }
            }
        }
        return NGEPlatform.platform;
    }

    public static synchronized void setBrowserInterceptor(BrowserInterceptor interceptor) {
        if (NGEPlatform.browserInterceptor != null) throw new IllegalStateException("Browser interceptor already set");
        NGEPlatform.browserInterceptor = interceptor;
    }

    public static BrowserInterceptor getBrowserInterceptor() {
        return NGEPlatform.browserInterceptor;
    }

    public static synchronized void setStoreInterceptor(VStoreInterceptor interceptor) {
        if (NGEPlatform.storeInterceptor != null) throw new IllegalStateException("Store interceptor already set");
        NGEPlatform.storeInterceptor = interceptor;
    }

    public static VStoreInterceptor getStoreInterceptor() {
        return NGEPlatform.storeInterceptor;
    }

    public abstract byte[] generatePrivateKey();

    /**
     * Generates a private key using a buffer-oriented representation.
     *
     * <p>The default implementation preserves the existing array implementation.
     * Platforms with a native/shared-buffer boundary should override this method.</p>
     */
    public ByteBuffer generatePrivateKeyBuffer() {
        return wrapBinaryResult(generatePrivateKey());
    }

    public abstract byte[] genPubKey(byte[] secKey);

    public ByteBuffer genPubKey(ByteBuffer secKey) {
        return wrapBinaryResult(genPubKey(copyRemaining(secKey)));
    }

    /**
     * Serializes an owned JSON-compatible tree with JSON.stringify semantics.
     * Java numbers are converted to JavaScript Numbers (binary64); NaN and infinity become null.
     * Ordered maps preserve string-key insertion order, with array-index keys first in numeric order.
     * Use LinkedHashMap when constructing JSON objects; unordered maps cannot recover insertion history.
     */
    public abstract String toJSON(Collection obj);

    public abstract String toJSON(Map obj);

    /**
     * Whether the JSON writer escapes only syntax, control characters and
     * unpaired UTF-16 surrogates, without extra HTML or script escaping.
     * Callers must still respect the writer's numeric precision.
     */
    public boolean supportsMinimalJSONEscaping() {
        return false;
    }

    /** Hashes the UTF-8 JSON representation, allowing native writers to avoid a string round trip. */
    public String sha256JSON(Collection obj) {
        return sha256(toJSON(obj));
    }

    public AsyncTask<String> sha256JSONAsync(Collection obj) {
        return wrapPromise((resolve, reject) -> {
            try {
                resolve.accept(sha256JSON(obj));
            } catch (Throwable error) {
                reject.accept(error);
            }
        });
    }

    /** Parses JSON trees; objects returned as maps retain JavaScript property order recursively. */
    public abstract <T> T fromJSON(String json, Class<T> claz);

    /**
     * Parses an object with typed reads and owned immutable string rows.
     *
     * @throws IllegalArgumentException if the JSON root is not an object
     */
    @SuppressWarnings("unchecked")
    public JsonObject parseJsonObject(String json) {
        Object root = fromJSON(json, Object.class);
        if (!(root instanceof Map)) throw new IllegalArgumentException("JSON root must be an object");
        return JsonObject.fromMap((Map<String, Object>) root);
    }

    public abstract byte[] secp256k1SharedSecret(byte[] privKey, byte[] pubKey);

    public ByteBuffer secp256k1SharedSecret(ByteBuffer privKey, ByteBuffer pubKey) {
        return wrapBinaryResult(secp256k1SharedSecret(copyRemaining(privKey), copyRemaining(pubKey)));
    }

    /**
     * Verifies whether a secp256k1 private key is valid.
     * A key is valid if it is 32 bytes long and its integer value is in [1, n-1],
     * where n is the secp256k1 curve order.
     *
     * @param privateKey raw private key (32 bytes)
     * @return true if valid, otherwise false
     */
    public abstract boolean secp256k1PrivateKeyVerify(byte[] privateKey);

    public boolean secp256k1PrivateKeyVerify(ByteBuffer privateKey) {
        return secp256k1PrivateKeyVerify(copyRemaining(privateKey));
    }

    /**
     * Verifies whether a secp256k1 public key is valid.
     * It must be an SEC1 compressed key (33 bytes) or uncompressed key (65 bytes),
     * decodable on the curve and not at infinity.
     *
     * @param publicKey SEC1 compressed or uncompressed public key
     * @return true if valid, otherwise false
     */
    public abstract boolean secp256k1PublicKeyVerify(byte[] publicKey);

    public boolean secp256k1PublicKeyVerify(ByteBuffer publicKey) {
        return secp256k1PublicKeyVerify(copyRemaining(publicKey));
    }

    /**
     * Derives a secp256k1 public key from a private key.
     *
     * @param privateKey raw private key (32 bytes), valid
     * @param compressed true for compressed output (33 bytes), false for uncompressed output (65 bytes)
     * @return SEC1 public key in the requested format
     * @throws IllegalArgumentException if the private key is invalid
     */
    public abstract byte[] secp256k1PublicKeyCreate(byte[] privateKey, boolean compressed);

    public ByteBuffer secp256k1PublicKeyCreate(ByteBuffer privateKey, boolean compressed) {
        return wrapBinaryResult(secp256k1PublicKeyCreate(copyRemaining(privateKey), compressed));
    }

    /**
     * Signs a 32-byte hash with ECDSA over secp256k1 and returns a recoverable signature.
     * The signature must be in compact 64-byte format: r(32) || s(32),
     * with low-S normalization (BIP-62 style) for cross-platform stability.
     * recoveryId must be in [0..3].
     *
     * @param hash32 message hash (exactly 32 bytes)
     * @param privateKey raw private key (32 bytes), valid
     * @return recoverable signature containing signature64 and recoveryId
     * @throws IllegalArgumentException if inputs are invalid
     */
    public abstract Secp256k1RecoverableSignature secp256k1SignRecoverable(byte[] hash32, byte[] privateKey);

    public Secp256k1RecoverableSignature secp256k1SignRecoverable(ByteBuffer hash32, ByteBuffer privateKey) {
        return secp256k1SignRecoverable(copyRemaining(hash32), copyRemaining(privateKey));
    }

    /**
     * Recovers a secp256k1 public key from hash + recoverable signature.
     *
     * @param hash32 message hash (exactly 32 bytes)
     * @param signature64 compact 64-byte signature: r||s
     * @param recoveryId recovery id in [0..3]
     * @param compressed true for compressed output (33 bytes), false for uncompressed output (65 bytes)
     * @return recovered public key in the requested format
     * @throws IllegalArgumentException if inputs are invalid or recovery is impossible
     */
    public abstract byte[] secp256k1RecoverPublicKey(byte[] hash32, byte[] signature64, int recoveryId, boolean compressed);

    public ByteBuffer secp256k1RecoverPublicKey(ByteBuffer hash32, ByteBuffer signature64, int recoveryId, boolean compressed) {
        return wrapBinaryResult(
            secp256k1RecoverPublicKey(copyRemaining(hash32), copyRemaining(signature64), recoveryId, compressed)
        );
    }

    public abstract byte[] hmac(byte[] key, byte[] data1, byte[] data2);

    public ByteBuffer hmac(ByteBuffer key, ByteBuffer data1, ByteBuffer data2) {
        return wrapBinaryResult(hmac(copyRemaining(key), copyRemaining(data1), copyRemaining(data2)));
    }

    public abstract byte[] hkdf_extract(byte[] salt, byte[] ikm);

    public ByteBuffer hkdf_extract(ByteBuffer salt, ByteBuffer ikm) {
        return wrapBinaryResult(hkdf_extract(copyRemaining(salt), copyRemaining(ikm)));
    }

    public abstract byte[] hkdf_expand(byte[] prk, byte[] info, int length);

    public ByteBuffer hkdf_expand(ByteBuffer prk, ByteBuffer info, int length) {
        return wrapBinaryResult(hkdf_expand(copyRemaining(prk), copyRemaining(info), length));
    }

    public abstract String base64encode(byte[] data);

    public String base64encode(ByteBuffer data) {
        return base64encode(copyRemaining(data));
    }

    public abstract byte[] base64decode(String data);

    public ByteBuffer base64decodeBuffer(String data) {
        return wrapBinaryResult(base64decode(data));
    }

    public abstract byte[] chacha20(byte[] key, byte[] nonce, byte[] data, boolean forEncryption);

    public ByteBuffer chacha20(ByteBuffer key, ByteBuffer nonce, ByteBuffer data, boolean forEncryption) {
        return wrapBinaryResult(chacha20(copyRemaining(key), copyRemaining(nonce), copyRemaining(data), forEncryption));
    }

    public abstract WebsocketTransport newTransport();

    public abstract RTCTransport newRTCTransport(Duration p2pAttemptTimeout, String connId, Collection<String> stunServers);

    public abstract String sha256(String data);

    public AsyncTask<String> sha256Async(String data) {
        return wrapPromise((resolve, reject) -> {
            try {
                resolve.accept(sha256(data));
            } catch (Throwable error) {
                reject.accept(error);
            }
        });
    }

    public abstract byte[] sha256(byte[] data);

    public ByteBuffer sha256(ByteBuffer data) {
        return wrapBinaryResult(sha256(copyRemaining(data)));
    }

    public abstract String schnorrSign(String data, byte privKey[]) throws FailedToSignException;

    /**
     * Creates a signer that may prepare public key state once. The supplier is
     * consulted for every signature, so key destruction remains effective.
     * It must supply the same key throughout the signer's lifetime; no private
     * key snapshot is retained by this factory. Platforms without a prepared
     * implementation preserve their existing signing path.
     */
    public SchnorrSigner createSchnorrSigner(Supplier<ByteBuffer> privateKey) {
        Objects.requireNonNull(privateKey, "privateKey");
        return data -> schnorrSignAsync(data, privateKey.get());
    }

    public String schnorrSign(String data, ByteBuffer privKey) throws FailedToSignException {
        return schnorrSign(data, copyRemaining(privKey));
    }

    public abstract boolean schnorrVerify(String data, String sign, byte pubKey[]);

    public boolean schnorrVerify(String data, String sign, ByteBuffer pubKey) {
        return schnorrVerify(data, sign, copyRemaining(pubKey));
    }

    public abstract AsyncTask<String> schnorrSignAsync(String data, byte privKey[]);

    public AsyncTask<String> schnorrSignAsync(String data, ByteBuffer privKey) {
        return schnorrSignAsync(data, copyRemaining(privKey));
    }

    public abstract AsyncTask<Boolean> schnorrVerifyAsync(String data, String sign, byte pubKey[]);

    public AsyncTask<Boolean> schnorrVerifyAsync(String data, String sign, ByteBuffer pubKey) {
        return schnorrVerifyAsync(data, sign, copyRemaining(pubKey));
    }

    /**
     * This generically named method is deprecated in favor of {@link #schnorrSign(String, byte[])}
     * that does the same
     */
    @Deprecated
    public String sign(String data, byte privKey[]) throws FailedToSignException {
        return schnorrSign(data, privKey);
    }

    /**
     * This generically named method is deprecated in favor of {@link #schnorrVerify(String, String, byte[])}
     * that does the same
     */
    @Deprecated
    public boolean verify(String data, String sign, byte pubKey[]) {
        return schnorrVerify(data, sign, pubKey);
    }

    /**
     * This generically named method is deprecated in favor of {@link #schnorrSignAsync(String, byte[])}
     * that does the same
     */
    @Deprecated
    public AsyncTask<String> signAsync(String data, byte privKey[]) {
        return schnorrSignAsync(data, privKey);
    }

    /**
     * This generically named method is deprecated in favor of {@link #schnorrVerifyAsync(String, String, byte[])}
     * that does the same
     */
    @Deprecated
    public AsyncTask<Boolean> verifyAsync(String data, String sign, byte pubKey[]) {
        return schnorrVerifyAsync(data, sign, pubKey);
    }

    public abstract byte[] randomBytes(int n);

    public ByteBuffer randomBytesBuffer(int n) {
        return wrapBinaryResult(randomBytes(n));
    }

    public final Executor getExecutor() {
        return getExecutor(null, true, -1, -1);
    }

    public final Executor getExecutor(int threads) {
        return getExecutor(null, true, threads, threads);
    }

    public final Executor getExecutor(int minThreads, int maxThreads) {
        return getExecutor(null, true, minThreads, maxThreads);
    }

    public final Executor getExecutor(boolean compute) {
        return getExecutor(null, compute, -1, -1);
    }

    public final Executor getExecutor(boolean compute, int threads) {
        return getExecutor(null, compute, threads, threads);
    }

    public final Executor getExecutor(boolean compute, int minThreads, int maxThreads) {
        return getExecutor(null, compute, minThreads, maxThreads);
    }

    public final Executor getExecutor(Object hint) {
        return getExecutor(hint, true, -1, -1);
    }

    public final Executor getExecutor(Object hint, int threads) {
        return getExecutor(hint, true, threads, threads);
    }

    public final Executor getExecutor(Object hint, int minThreads, int maxThreads) {
        return getExecutor(hint, true, minThreads, maxThreads);
    }

    public final Executor getExecutor(Object hint, boolean compute) {
        return getExecutor(hint, compute, -1, -1);
    }

    public final Executor getExecutor(Object hint, boolean compute, int threads) {
        return getExecutor(hint, compute, threads, threads);
    }

    /**
     * Returns a platform-owned executor. The hint is passed through unchanged;
     * its string representation names the work. The platform may share workers.
     * Omitted options select computation and automatic sizing.
     *
     * @param hint optional caller, class or task name
     * @param compute true for CPU work, false for tasks that may block
     * @param minThreads core workers, or -1 for the platform default
     * @param maxThreads maximum workers, or -1 for the platform default
     * @return an executor that the caller must not shut down
     * @throws IllegalArgumentException if a bound is not positive or -1, or the bounds are reversed
     */
    public abstract Executor getExecutor(Object hint, boolean compute, int minThreads, int maxThreads);

    protected static void validateExecutorBounds(int minThreads, int maxThreads) {
        if ((minThreads != -1 && minThreads < 1) || (maxThreads != -1 && maxThreads < 1)
            || (maxThreads != -1 && minThreads > maxThreads)) {
            throw new IllegalArgumentException("Invalid executor worker range: " + minThreads + ".." + maxThreads);
        }
    }

    /**
     * Name the task only while it is running. Shared workers must not retain
     * the previous caller's name or a reference to the caller itself.
     */
    protected static Executor namedExecutor(Object hint, Executor executor) {
        if (hint == null) return executor;
        String name = hint.toString();
        return task -> {
            Objects.requireNonNull(task);
            executor.execute(() -> {
                Thread thread = Thread.currentThread();
                String previous = thread.getName();
                thread.setName(name);
                try {
                    task.run();
                } finally {
                    thread.setName(previous);
                }
            });
        };
    }

    /**
     * Shares native workers by workload and resolved bounds, not by caller.
     * A task must never fall back to running on the submitting render thread.
     */
    protected final synchronized Executor workerPool(boolean compute, int minThreads, int maxThreads) {
        validateExecutorBounds(minThreads, maxThreads);
        if (workerPoolsClosed) throw new RejectedExecutionException("Platform workers already shut down");
        int processors = Runtime.getRuntime().availableProcessors();
        int defaultMax = compute ? Math.max(1, Math.min(4, processors / 2)) : Math.max(4, Math.min(16, processors * 2));
        int max = maxThreads == -1 ? Math.max(minThreads, defaultMax) : maxThreads;
        int min = minThreads == -1 ? (compute ? max : Math.min(2, max)) : minThreads;
        String key = (compute ? "nge-compute-" : "nge-io-") + min + "-" + max;
        WorkerQueue existing = workerPools.get(key);
        if (existing != null) return existing.executor;

        AtomicInteger sequence = new AtomicInteger();
        WorkerQueue queue = new WorkerQueue();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(min, max, 30, TimeUnit.SECONDS, queue, task -> {
            Thread worker = new Thread(task, key + "-" + sequence.incrementAndGet());
            worker.setDaemon(true);
            worker.setPriority(Thread.NORM_PRIORITY);
            return worker;
        });
        queue.pool = pool;
        // Another submitter may take the last worker slot between offer and addWorker.
        pool.setRejectedExecutionHandler((task, owner) -> {
            if (owner.isShutdown() || !queue.enqueue(task) || (owner.isShutdown() && owner.remove(task))) {
                throw new RejectedExecutionException("Executor closed or queue full: " + key);
            }
        });
        queue.executor = pool::execute;
        workerPools.put(key, queue);
        return queue.executor;
    }

    protected final synchronized void shutdownWorkerPools() {
        workerPoolsClosed = true;
        for (WorkerQueue queue : workerPools.values()) queue.pool.shutdownNow();
        workerPools.clear();
    }

    /**
     * Grow to the requested maximum when all workers are busy. The default
     * ThreadPoolExecutor policy only grows once the entire queue is full.
     */
    private static final class WorkerQueue extends LinkedBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;
        private transient ThreadPoolExecutor pool;
        private transient Executor executor;

        WorkerQueue() {
            super(1024);
        }

        @Override
        public boolean offer(Runnable task) {
            int workers = pool.getPoolSize();
            if (workers < pool.getMaximumPoolSize() && pool.getActiveCount() + size() >= workers) return false;
            return super.offer(task);
        }

        boolean enqueue(Runnable task) {
            return super.offer(task);
        }
    }

    public final AsyncExecutor newAsyncExecutor() {
        return newAsyncExecutor(null);
    }

    public abstract AsyncExecutor newAsyncExecutor(Object hint);

    /**
     * @deprecated use {@link #newAsyncExecutor(Object)} instead
     */
    @Deprecated
    public final AsyncExecutor newRelayExecutor() {
        return newAsyncExecutor("relay");
    }

    /**
     * @deprecated use {@link #newAsyncExecutor(Object)} instead
     */
    @Deprecated
    public final AsyncExecutor newSubscriptionExecutor() {
        return newAsyncExecutor("sub");
    }

    /**
     * @deprecated use {@link #newAsyncExecutor(Object)} instead
     */
    @Deprecated
    public final AsyncExecutor newSignerExecutor() {
        return newAsyncExecutor("signer");
    }

    /**
     * @deprecated use {@link #newAsyncExecutor(Object)} instead
     */
    @Deprecated
    public final AsyncExecutor newPoolExecutor() {
        return newAsyncExecutor("pool");
    }

    public abstract <T> AsyncTask<T> promisify(BiConsumer<Consumer<T>, Consumer<Throwable>> func, AsyncExecutor executor);

    public abstract <T> AsyncTask<T> wrapPromise(BiConsumer<Consumer<T>, Consumer<Throwable>> func);

    private static boolean isCancellation(Throwable failure) {
        for (int depth=0; failure!=null && depth<8; depth++,failure=failure.getCause())
            if (failure instanceof java.util.concurrent.CancellationException) return true;
        return false;
    }

    /**
     * Waits for all promises to resolve.
     * <p>
     * If one of the promises fails, the returned promise is fails with the same error.
     * </p>
     *
     * @param <T> the type of the promises
     * @param promises the list of promises
     * @return a promise that resolves to a list of results
     */
    public <T> AsyncTask<List<T>> awaitAll(List<AsyncTask<T>> promises) {
        return wrapPromise((res, rej) -> {
            if (promises.size() == 0) {
                res.accept(new ArrayList<>());
                return;
            }

            AtomicInteger count = new AtomicInteger(promises.size());
            List<T> results = new ArrayList<>(count.get());
            for (int i = 0; i < count.get(); i++) {
                results.add(null);
            }

            for (int i = 0; i < promises.size(); i++) {
                final int index = i;
                AsyncTask<T> promise = promises.get(i);

                promise
                    .catchException(e -> {
                        if (!isCancellation(e)) logger.log(Level.WARNING, "Error in awaitAll", e);
                        rej.accept(e);
                    })
                    .then(result -> {
                        int remaining = count.decrementAndGet();
                        synchronized (results) {
                            results.set(index, result);
                        }
                        if (remaining == 0) {
                            res.accept(results);
                        }
                        return null;
                    });
            }
        });
    }

    /**
     * Waits for any promise to resolve.
     * @param <T> the type of the promises
     * @param promises the list of promises
     * @return a promise that resolves to the result of the first resolved promise
     *
     * <p>
     * If all promises fail, the returned promise fails with an exception, otherwise it resolves
     * with the result of the first resolved promise.
     * </p>
     */
    public <T> AsyncTask<T> awaitAny(List<AsyncTask<T>> promises) {
        return wrapPromise((res, rej) -> {
            if (promises.size() == 0) {
                res.accept(null);
                return;
            }
            AtomicInteger count = new AtomicInteger(promises.size());
            AtomicBoolean resolved = new AtomicBoolean(false);
            for (int i = 0; i < promises.size(); i++) {
                AsyncTask<T> promise = promises.get(i);
                promise
                    .catchException(e -> {
                        if (!isCancellation(e)) logger.log(Level.WARNING, "Error in awaitAny " + e);
                        int remaining = count.decrementAndGet();
                        if (remaining == 0) {
                            rej.accept(new Exception("All promises failed"));
                        }
                    })
                    .then(result -> {
                        if (!resolved.getAndSet(true)) {
                            res.accept(result);
                        }
                        return null;
                    });
            }
        });
    }

    /**
     * Waits for any promise to resolve and match the filter.
     * Same as awaitAny but with a filter that the result must match.
     * If the result does not match the filter, it is ignored and the next promise is
     * waited for.
     *
     * <p>
     * If all promises fail or none match the filter, the returned promise fails with an exception,
     * otherwise it resolves with the result of the first resolved promise that matches the filter.
     * </p>
     *
     * @param <T>  the type of the promises
     * @param promises the list of promises
     * @param filter the filter to match
     * @return a promise that resolves to the result of the first resolved promise that matches the filter
     */
    public <T> AsyncTask<T> awaitAny(List<AsyncTask<T>> promises, Predicate<T> filter) {
        return wrapPromise((res, rej) -> {
            if (promises.size() == 0) {
                res.accept(null);
                return;
            }

            AtomicInteger count = new AtomicInteger(promises.size());
            AtomicBoolean resolved = new AtomicBoolean(false);

            for (int i = 0; i < promises.size(); i++) {
                AsyncTask<T> promise = promises.get(i);
                promise
                    .catchException(e -> {
                        if (!isCancellation(e)) logger.log(Level.WARNING, "Error in awaitAny with filter", e);
                        int remaining = count.decrementAndGet();
                        if (remaining == 0) {
                            rej.accept(new Exception("All promises failed"));
                        }
                    })
                    .then(result -> {
                        if (resolved.get()) {
                            return null;
                        }
                        if (filter.test(result)) {
                            if (!resolved.getAndSet(true)) {
                                res.accept(result);
                            }
                        } else {
                            int remaining = count.decrementAndGet();
                            if (remaining == 0 && !resolved.get()) {
                                rej.accept(new Exception("No promises matched the filter"));
                            }
                        }
                        return null;
                    });
            }
        });
    }

    /**
     * Awaits for all promises to settle (either resolve or reject).
     * The returned promise always resolves with the list of all promises.
     * @param <T> the type of the promises
     * @param promises the list of promises
     * @return a promise that resolves to the list of all promises
     */
    public <T> AsyncTask<List<AsyncTask<T>>> awaitAllSettled(List<AsyncTask<T>> promises) {
        return wrapPromise((res, rej) -> {
            if (promises.size() == 0) {
                res.accept(new ArrayList<>());
                return;
            }
            AtomicInteger count = new AtomicInteger(promises.size());
            for (int i = 0; i < promises.size(); i++) {
                AsyncTask<T> promise = promises.get(i);
                promise
                    .catchException(e -> {
                        int remaining = count.decrementAndGet();
                        if (remaining == 0) {
                            res.accept(promises);
                        }
                    })
                    .then(result -> {
                        int remaining = count.decrementAndGet();
                        if (remaining == 0) {
                            res.accept(promises);
                        }
                        return null;
                    });
            }
        });
    }

    public abstract long getTimestampSeconds();

    public abstract <T> Queue<T> newConcurrentQueue(Class<T> claz);

    public AsyncTask<String> httpGet(String url, Duration timeout, Map<String, String> headers) {
        return wrapPromise((res, rej) -> {
            httpRequest("GET", url, timeout, headers)
                .then(r -> {
                    if (!r.status()) {
                        rej.accept(new IOException("HTTP error: " + r.statusCode()));
                    } else {
                        byte[] data = r.body();
                        res.accept(new String(data, StandardCharsets.UTF_8));
                    }
                    return null;
                })
                .catchException(e -> {
                    rej.accept(e);
                });
        });
    }

    /**
     * @deprecated use {@link #httpRequest(String, String, byte[], Duration, Map)} instead
     */
    @Deprecated
    public AsyncTask<byte[]> httpGetBytes(String url, Duration timeout, Map<String, String> headers) {
        return wrapPromise((res, rej) -> {
            httpRequest("GET", url, timeout, headers)
                .then(r -> {
                    if (!r.status()) {
                        rej.accept(new IOException("HTTP error: " + r.statusCode()));
                    } else {
                        byte[] data = r.body();
                        res.accept(data);
                    }
                    return null;
                })
                .catchException(e -> {
                    rej.accept(e);
                });
        });
    }

    public abstract AsyncTask<NGEHttpResponse> httpRequest(
        String method,
        String inurl,
        byte[] body,
        Duration timeout,
        Map<String, String> headers
    );

    /**
     * Issues an HTTP request without a request body.
     */
    public AsyncTask<NGEHttpResponse> httpRequest(String method, String inurl, Duration timeout, Map<String, String> headers) {
        return httpRequest(method, inurl, (byte[]) null, timeout, headers);
    }

    /**
     * Buffer-oriented overload of {@link #httpRequest(String, String, byte[], Duration, Map)}.
     * The default implementation adapts to the established array API; platforms
     * with a direct/shared-buffer HTTP boundary should override it.
     */
    public AsyncTask<NGEHttpResponse> httpRequest(
        String method,
        String inurl,
        ByteBuffer body,
        Duration timeout,
        Map<String, String> headers
    ) {
        return httpRequest(method, inurl, body == null ? null : copyRemaining(body), timeout, headers);
    }

    public abstract AsyncTask<NGEHttpResponseStream> httpRequestStream(
        String method,
        String inurl,
        byte[] body,
        Duration timeout,
        Map<String, String> headers
    );

    public abstract void setClipboardContent(String data);

    public abstract AsyncTask<String> getClipboardContent();

    public abstract void openInWebBrowser(String url);

    public abstract byte[] scrypt(byte[] P, byte[] S, int N, int r, int p, int dkLen);

    /**
     * Buffer convenience for scrypt. The default adapter is intentionally used
     * by TeaVM as well: scrypt's cost dominates the small password/salt/output
     * transfers, so a separate direct-buffer asynchronous bridge would add
     * complexity without a meaningful performance benefit.
     */
    public ByteBuffer scrypt(ByteBuffer password, ByteBuffer salt, int n, int r, int p, int dkLen) {
        return wrapBinaryResult(scrypt(copyRemaining(password), copyRemaining(salt), n, r, p, dkLen));
    }

    public abstract byte[] xchacha20poly1305(
        byte[] key,
        byte[] nonce,
        byte[] data,
        byte[] associatedData,
        boolean forEncryption
    );

    public ByteBuffer xchacha20poly1305(
        ByteBuffer key,
        ByteBuffer nonce,
        ByteBuffer data,
        ByteBuffer associatedData,
        boolean forEncryption
    ) {
        return wrapBinaryResult(
            xchacha20poly1305(
                copyRemaining(key),
                copyRemaining(nonce),
                copyRemaining(data),
                copyRemaining(associatedData),
                forEncryption
            )
        );
    }

    public abstract String nfkc(String str);

    public abstract VStore getDataStore(String appName, String storeName);

    public abstract VStore getCacheStore(String appName, String cacheName);

    public abstract Runnable registerFinalizer(Object obj, Runnable finalizer);

    private static final List<String> LOCAL_HOSTS = List.of("localhost", "localhost.localdomain", "local", "localdomain");

    /**
     * Checks if the given URI is a loopback address.
     * Polyfill for non jcl compliant platforms.
     *
     * This method should be overriden by a platform specific implementation
     * @param uri the URI to check
     * @return true if the URI is a loopback address, false otherwise
     */
    public boolean isLoopbackAddress(URI uri) {
        String host = uri.getHost().toLowerCase();
        if (
            host.isEmpty() ||
            LOCAL_HOSTS.contains(host) ||
            host.startsWith("127.") ||
            host.startsWith("0.") ||
            host.equals("::1") ||
            host.equalsIgnoreCase("0:0:0:0:0:0:0:1")
        ) {
            return true;
        }
        return false;
    }

    public abstract InputStream openResource(String resourceName) throws IOException;

    /**
     * Encrypts or decrypts data using AES-256 in CBC mode with PKCS7 padding.
     *
     * @param key           A 32-byte key for AES-256
     * @param iv            A 16-byte initialization vector
     * @param data          The data to encrypt or decrypt
     * @param forEncryption True for encryption, false for decryption
     * @return The encrypted or decrypted data
     */
    public abstract byte[] aes256cbc(byte[] key, byte[] iv, byte[] data, boolean forEncryption);

    public ByteBuffer aes256cbc(ByteBuffer key, ByteBuffer iv, ByteBuffer data, boolean forEncryption) {
        return wrapBinaryResult(aes256cbc(copyRemaining(key), copyRemaining(iv), copyRemaining(data), forEncryption));
    }

    private final AtomicReference<ExecutionQueue> vstoreQueue = new AtomicReference<>(null);

    public ExecutionQueue getVStoreQueue() {
        return vstoreQueue.updateAndGet(current -> {
            if (current == null) {
                return newExecutionQueue();
            }
            return current;
        });
    }

    public ExecutionQueue newExecutionQueue() {
        return new ExecutionQueue();
    }

    public ExecutionQueue newExecutionQueue(AsyncExecutor exc) {
        return new ExecutionQueue(exc);
    }

    /**
     * Run platform specific script
     */
    public void callFunction(String function, Object args, Consumer<Object> res, Consumer<Throwable> rej) {
        throw new UnsupportedOperationException("This platform does not support dynamic function calls");
    }

    public void canCallFunction(String function, Consumer<Boolean> res) {
        res.accept(false);
    }

    public abstract String getPlatformName();

    public void runInThread(Thread thread, Consumer<Runnable> enqueue, Runnable action) {
        Thread current = Thread.currentThread();
        if (thread.equals(current) && thread.getName().equals(current.getName())) {
            action.run();
        } else {
            enqueue.accept(action);
        }
    }

    public void panic(String err) {
        System.err.println(err);
        throw new RuntimeException("PANIC: " + err);
    }

    public MemoryLimits getMemoryLimits() {
        // The default limits are immutable. String and binary validation can
        // share them instead of allocating a policy object for every value.
        // Platforms can still override this method with their own policy.
        return DEFAULT_MEMORY_LIMITS;
    }

    public abstract NGEAllocator getNativeAllocator();

    protected static byte[] copyRemaining(ByteBuffer input) {
        if (input == null) {
            throw new NullPointerException("input");
        }
        ByteBuffer source = input.slice();
        byte[] result = new byte[source.remaining()];
        source.get(result);
        return result;
    }

    protected static ByteBuffer wrapBinaryResult(byte[] result) {
        return result == null ? null : ByteBuffer.wrap(result);
    }
}
