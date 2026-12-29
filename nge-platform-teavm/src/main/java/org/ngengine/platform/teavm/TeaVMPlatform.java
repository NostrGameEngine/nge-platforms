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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEAllocator;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;
import org.ngengine.platform.ThrowableFunction;
import org.ngengine.platform.VStore;
import org.ngengine.platform.secp256k1.Secp256k1RecoverableSignature;
import org.ngengine.platform.transport.NGEHttpResponse;
import org.ngengine.platform.transport.NGEHttpResponseStream;
import org.ngengine.platform.transport.RTCTransport;
import org.ngengine.platform.transport.WebsocketTransport;
import org.teavm.classlib.PlatformDetector;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSObject;

public class TeaVMPlatform extends NGEPlatform {

    @Override
    public boolean supportsMinimalJSONEscaping() {
        return true;
    }

    @Override
    public String sha256JSON(Collection obj) {
        return TeaVMBinds.sha256JSON(TeaVMJsConverter.toJSObject(obj));
    }

    @Override
    public AsyncTask<String> sha256JSONAsync(Collection obj) {
        return runAsync(() -> TeaVMBinds.sha256JSONAsync(TeaVMJsConverter.toJSObject(obj)).await().stringValue());
    }

    private static final NGEAllocator allocator = new TeaVMNGEAllocator();
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(60);
    private static final Cleaner CLEANER = Cleaner.create();
    private final TeaVMAsyncExecutor defaultExecutor = new TeaVMAsyncExecutor(this);
    private final Map<Integer, Executor> limitedExecutors = new LinkedHashMap<>();

    @Override
    public NGEAllocator getNativeAllocator() {
        return allocator;
    }

    @Override
    public byte[] generatePrivateKey() {
        try {
            byte[] prikey = TeaVMBinds.generatePrivateKey();
            verifyRandomness(prikey, 32);
            return prikey;
        } catch (Exception e) {
            panic("Failed to generate private key: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    @Override
    public ByteBuffer generatePrivateKeyBuffer() {
        try {
            ByteBuffer output = allocateOutput(32);
            finishOutput(output, TeaVMBinds.generatePrivateKeyBuffer(output));
            verifyRandomness(output, 32);
            return output;
        } catch (Exception e) {
            panic("Failed to generate private key: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    @Override
    public byte[] genPubKey(byte[] secKey) {
        return TeaVMBinds.genPubKey(secKey);
    }

    @Override
    public ByteBuffer genPubKey(ByteBuffer secKey) {
        ByteBuffer output = allocateOutput(32);
        return finishOutput(output, TeaVMBinds.genPubKeyBuffer(directInput(secKey), output));
    }

    @Override
    public String toJSON(Collection obj) {
        return stringifyJSON(TeaVMJsConverter.toJSObject(obj));
    }

    @Override
    public String toJSON(Map obj) {
        return stringifyJSON(TeaVMJsConverter.toJSObject(obj));
    }

    // The converter already produces a plain JSON tree without JS BigInts.
    // Serializing it directly avoids cloning the complete tree a second time.
    @JSBody(params = { "object" }, script = "return JSON.stringify(object);")
    private static native String stringifyJSON(JSObject object);

    @JSBody(
        params = "json",
        script = "const object = JSON.parse(json); " +
        "if (object === null || typeof object !== 'object' || Array.isArray(object)) " +
        "return null; " +
        // Typed reads must have the same own-property semantics as the Map decoder.
        "return Object.setPrototypeOf(object, null);"
    )
    private static native JSObject parseJSONTree(String json);

    @Override
    public org.ngengine.platform.JsonObject parseJsonObject(String json) {
        JSObject root = parseJSONTree(json);
        if (root == null) throw new IllegalArgumentException("JSON root must be an object");
        return new TeaVMJsonObject(root);
    }

    @Override
    public <T> T fromJSON(String json, Class<T> claz) {
        JSObject jsObj = (JSObject) TeaVMBinds.fromJSON(json);
        try {
            return TeaVMJsConverter.toJavaObject(jsObj, claz, true);
        } finally {
            if (
                PlatformDetector.isWebAssemblyGC() &&
                (Map.class.isAssignableFrom(claz) || List.class.isAssignableFrom(claz) || Set.class.isAssignableFrom(claz))
            ) {
                // These targets contain independent Java copies. Wasm's generic
                // wrappers may retain the parsed native containers until the
                // current JavaScript job ends, so release their child references.
                // Never consume objects supplied to the public converter.
                releaseParsedTree(jsObj);
            }
        }
    }

    @JSBody(
        params = "root",
        script = "const pending = [root]; while (pending.length) { " +
        "const node = pending.pop(); if (node && typeof node === 'object') { " +
        "const keys = Object.keys(node); for (let i = 0; i < keys.length; i++) { " +
        "const key = keys[i]; const value = node[key]; " +
        "if (value && typeof value === 'object') pending.push(value); node[key] = null; } } }"
    )
    private static native void releaseParsedTree(JSObject root);

    static Map<String, List<String>> normalizeHttpHeaders(String jsonHeaders) {
        // Fetch calls this from a native callback, where cooperative JSON conversion cannot yield.
        Map<String, Object> rawHeaders = TeaVMJsConverter.toJavaMap((JSObject) TeaVMBinds.fromJSON(jsonHeaders));
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (rawHeaders == null) {
            return out;
        }
        for (Map.Entry<String, Object> entry : rawHeaders.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            Object value = entry.getValue();
            List<String> values = new ArrayList<>();
            if (value instanceof List) {
                for (Object item : (List<?>) value) {
                    if (item != null) {
                        values.add(String.valueOf(item));
                    }
                }
            } else if (value != null) {
                values.add(String.valueOf(value));
            }
            out.put(key, values);
        }
        return out;
    }

    @Override
    public byte[] secp256k1SharedSecret(byte[] privKey, byte[] pubKey) {
        if (!secp256k1PrivateKeyVerify(privKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 private key");
        }
        if (!secp256k1PublicKeyVerify(pubKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 public key");
        }
        byte[] sharedPoint = TeaVMBinds.secp256k1SharedSecret(privKey, pubKey);
        if (!secp256k1PublicKeyVerify(sharedPoint)) {
            throw new IllegalArgumentException("Invalid secp256k1 shared point");
        }
        return sharedPoint;
    }

    @Override
    public ByteBuffer secp256k1SharedSecret(ByteBuffer privKey, ByteBuffer pubKey) {
        if (privKey == null || !secp256k1PrivateKeyVerify(privKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 private key");
        }
        if (pubKey == null || !secp256k1PublicKeyVerify(pubKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 public key");
        }
        ByteBuffer output = allocateOutput(33);
        ByteBuffer sharedPoint = finishOutput(
            output,
            TeaVMBinds.secp256k1SharedSecretBuffer(directInput(privKey), directInput(pubKey), output)
        );
        if (!secp256k1PublicKeyVerify(sharedPoint)) {
            throw new IllegalArgumentException("Invalid secp256k1 shared point");
        }
        return sharedPoint;
    }

    @Override
    public boolean secp256k1PrivateKeyVerify(byte[] privateKey) {
        return TeaVMBinds.secp256k1PrivateKeyVerify(privateKey);
    }

    @Override
    public boolean secp256k1PrivateKeyVerify(ByteBuffer privateKey) {
        return TeaVMBinds.secp256k1PrivateKeyVerifyBuffer(directInput(privateKey));
    }

    @Override
    public boolean secp256k1PublicKeyVerify(byte[] publicKey) {
        return TeaVMBinds.secp256k1PublicKeyVerify(publicKey);
    }

    @Override
    public boolean secp256k1PublicKeyVerify(ByteBuffer publicKey) {
        return TeaVMBinds.secp256k1PublicKeyVerifyBuffer(directInput(publicKey));
    }

    @Override
    public byte[] secp256k1PublicKeyCreate(byte[] privateKey, boolean compressed) {
        return TeaVMBinds.secp256k1PublicKeyCreate(privateKey, compressed);
    }

    @Override
    public ByteBuffer secp256k1PublicKeyCreate(ByteBuffer privateKey, boolean compressed) {
        ByteBuffer output = allocateOutput(compressed ? 33 : 65);
        return finishOutput(output, TeaVMBinds.secp256k1PublicKeyCreateBuffer(directInput(privateKey), compressed, output));
    }

    @Override
    public Secp256k1RecoverableSignature secp256k1SignRecoverable(byte[] hash32, byte[] privateKey) {
        byte[] recovered = TeaVMBinds.secp256k1SignRecoverable(hash32, privateKey);
        if (recovered == null || recovered.length != 65) {
            throw new IllegalArgumentException("Recoverable signature must be 65 bytes");
        }

        int recoveryId = recovered[0] & 0xFF;
        if (recoveryId > 3) {
            throw new IllegalArgumentException("recoveryId must be in [0..3]");
        }

        byte[] signature64 = Arrays.copyOfRange(recovered, 1, 65);
        return new Secp256k1RecoverableSignature(signature64, recoveryId);
    }

    @Override
    public Secp256k1RecoverableSignature secp256k1SignRecoverable(ByteBuffer hash32, ByteBuffer privateKey) {
        ByteBuffer recovered = allocateOutput(65);
        finishOutput(
            recovered,
            TeaVMBinds.secp256k1SignRecoverableBuffer(directInput(hash32), directInput(privateKey), recovered)
        );

        int recoveryId = recovered.get(0) & 0xff;
        byte[] signature64 = new byte[64];
        ByteBuffer signatureView = recovered.duplicate();
        signatureView.position(1);
        signatureView.get(signature64);
        return new Secp256k1RecoverableSignature(signature64, recoveryId);
    }

    @Override
    public byte[] secp256k1RecoverPublicKey(byte[] hash32, byte[] signature64, int recoveryId, boolean compressed) {
        return TeaVMBinds.secp256k1RecoverPublicKey(hash32, signature64, recoveryId, compressed);
    }

    @Override
    public ByteBuffer secp256k1RecoverPublicKey(ByteBuffer hash32, ByteBuffer signature64, int recoveryId, boolean compressed) {
        ByteBuffer output = allocateOutput(compressed ? 33 : 65);
        return finishOutput(
            output,
            TeaVMBinds.secp256k1RecoverPublicKeyBuffer(
                directInput(hash32),
                directInput(signature64),
                recoveryId,
                compressed,
                output
            )
        );
    }

    @Override
    public byte[] hmac(byte[] key, byte[] data1, byte[] data2) {
        return TeaVMBinds.hmac(key, data1, data2);
    }

    @Override
    public ByteBuffer hmac(ByteBuffer key, ByteBuffer data1, ByteBuffer data2) {
        ByteBuffer output = allocateOutput(32);
        return finishOutput(output, TeaVMBinds.hmacBuffer(directInput(key), directInput(data1), directInput(data2), output));
    }

    @Override
    public byte[] hkdf_extract(byte[] salt, byte[] ikm) {
        return TeaVMBinds.hkdf_extract(salt, ikm);
    }

    @Override
    public ByteBuffer hkdf_extract(ByteBuffer salt, ByteBuffer ikm) {
        ByteBuffer output = allocateOutput(32);
        return finishOutput(output, TeaVMBinds.hkdfExtractBuffer(directInput(salt), directInput(ikm), output));
    }

    @Override
    public byte[] hkdf_expand(byte[] prk, byte[] info, int length) {
        return TeaVMBinds.hkdf_expand(prk, info, length);
    }

    @Override
    public ByteBuffer hkdf_expand(ByteBuffer prk, ByteBuffer info, int length) {
        ByteBuffer output = allocateOutput(length);
        return finishOutput(output, TeaVMBinds.hkdfExpandBuffer(directInput(prk), directInput(info), length, output));
    }

    @Override
    public String base64encode(byte[] data) {
        return TeaVMBinds.base64encode(data);
    }

    @Override
    public String base64encode(ByteBuffer data) {
        return TeaVMBinds.base64encodeBuffer(directInput(data));
    }

    @Override
    public byte[] base64decode(String data) {
        return TeaVMBinds.base64decode(data);
    }

    @Override
    public ByteBuffer base64decodeBuffer(String data) {
        int capacity = Math.max(1, ((data.length() + 3) / 4) * 3);
        ByteBuffer output = allocateOutput(capacity);
        return finishOutput(output, TeaVMBinds.base64decodeBuffer(data, output));
    }

    @Override
    public byte[] chacha20(byte[] key, byte[] nonce, byte[] data, boolean forEncryption) {
        return TeaVMBinds.chacha20(key, nonce, data);
    }

    @Override
    public ByteBuffer chacha20(ByteBuffer key, ByteBuffer nonce, ByteBuffer data, boolean forEncryption) {
        ByteBuffer input = directInput(data);
        ByteBuffer output = allocateOutput(input.remaining());
        return finishOutput(output, TeaVMBinds.chacha20Buffer(directInput(key), directInput(nonce), input, output));
    }

    @Override
    public String sha256(String data) {
        Objects.requireNonNull(data, "data");
        return TeaVMBinds.sha256String(data);
    }

    @Override
    public AsyncTask<String> sha256Async(String data) {
        Objects.requireNonNull(data, "data");
        return runAsync(() -> TeaVMBinds.sha256StringAsync(data).await().stringValue());
    }

    @Override
    public byte[] sha256(byte[] data) {
        return TeaVMBinds.sha256(data);
    }

    @Override
    public ByteBuffer sha256(ByteBuffer data) {
        ByteBuffer output = allocateOutput(32);
        return finishOutput(output, TeaVMBinds.sha256Buffer(directInput(data), output));
    }

    @Override
    public String schnorrSign(String data, byte priv[]) {
        byte dataB[] = NGEUtils.hexToByteArray(data);
        byte sig[] = TeaVMBinds.sign(dataB, priv);
        return NGEUtils.bytesToHex(sig);
    }

    @Override
    public String schnorrSign(String data, ByteBuffer privKey) {
        try {
            return TeaVMBinds.signHex(data, directInput(privKey));
        } catch (RuntimeException error) {
            // Preserve Java input-validation errors without decoding valid hex
            // twice on the normal path. Noble performs the native decoding.
            NGEUtils.hexToByteArray(data);
            throw error;
        }
    }

    @Override
    public boolean schnorrVerify(String data, String sign, byte pub[]) {
        byte dataB[] = NGEUtils.hexToByteArray(data);
        byte sig[] = NGEUtils.hexToByteArray(sign);
        return TeaVMBinds.verify(dataB, pub, sig);
    }

    @Override
    public boolean schnorrVerify(String data, String sign, ByteBuffer pubKey) {
        try {
            return TeaVMBinds.verifyHex(data, directInput(pubKey), sign);
        } catch (RuntimeException error) {
            NGEUtils.hexToByteArray(data);
            NGEUtils.hexToByteArray(sign);
            throw error;
        }
    }

    private void verifyRandomness(byte bytes[], int n) throws Exception {
        if (n <= 0) throw new IllegalArgumentException("Requested byte length must be positive");

        if (bytes == null) throw new Exception("Received null bytes");
        if (bytes.length != n) throw new Exception("Generated bytes length mismatch: expected " + n + ", got " + bytes.length);

        boolean allZero = true;
        boolean allSame = true;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] != 0) allZero = false;
            if (i > 0 && bytes[i] != bytes[i - 1]) allSame = false;
        }
        if (allZero) throw new Exception("Generated bytes are all zero");
        if (allSame) throw new Exception("Generated bytes are all the same value");
    }

    private void verifyRandomness(ByteBuffer bytes, int n) throws Exception {
        if (n <= 0) throw new IllegalArgumentException("Requested byte length must be positive");
        if (bytes == null) throw new Exception("Received null bytes");
        if (bytes.remaining() != n) {
            throw new Exception("Generated bytes length mismatch: expected " + n + ", got " + bytes.remaining());
        }

        boolean allZero = true;
        boolean allSame = true;
        byte first = bytes.get(bytes.position());
        for (int i = 0; i < bytes.remaining(); i++) {
            byte value = bytes.get(bytes.position() + i);
            if (value != 0) allZero = false;
            if (i > 0 && value != first) allSame = false;
        }
        if (allZero) throw new Exception("Generated bytes are all zero");
        if (allSame) throw new Exception("Generated bytes are all the same value");
    }

    @Override
    public byte[] randomBytes(int n) {
        try {
            byte[] bytes = TeaVMBinds.randomBytes(n);
            verifyRandomness(bytes, n);
            return bytes;
        } catch (Exception e) {
            panic("Failed to generate random bytes: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    @Override
    public ByteBuffer randomBytesBuffer(int n) {
        try {
            ByteBuffer output = allocateOutput(n);
            finishOutput(output, TeaVMBinds.randomBytesBuffer(output));
            verifyRandomness(output, n);
            return output;
        } catch (Exception e) {
            panic("Failed to generate random bytes: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    @Override
    public long getTimestampSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    static class TeaVMPromise<T> {

        public T result;
        public Throwable error;
        public boolean completed = false;
        public boolean failed = false;
        private final List<Consumer<T>> thenCallbacks = new ArrayList<>();
        private final List<Consumer<Throwable>> catchCallbacks = new ArrayList<>();
        private final JSObject promiseHandle;

        public TeaVMPromise() {
            promiseHandle = TeaVMBinds.newPromise();
        }

        public void resolve(T value) {
            if (!completed) {
                this.result = value;
                this.completed = true;
                for (Consumer<T> callback : thenCallbacks) {
                    callback.accept(value);
                }
                thenCallbacks.clear();
                catchCallbacks.clear();
                TeaVMBinds.resolvePromise(this.promiseHandle);
            }
        }

        public void reject(Throwable error) {
            if (!completed) {
                this.error = error;
                this.completed = true;
                this.failed = true;
                for (Consumer<Throwable> callback : catchCallbacks) {
                    callback.accept(error);
                }
                thenCallbacks.clear();
                catchCallbacks.clear();
                TeaVMBinds.rejectPromise(this.promiseHandle);
            }
        }

        public TeaVMPromise<T> then(Consumer<T> onFulfilled) {
            if (completed && !failed) {
                onFulfilled.accept(result);
            } else if (!completed) {
                thenCallbacks.add(onFulfilled);
            }
            return this;
        }

        public TeaVMPromise<T> catchError(Consumer<Throwable> onRejected) {
            if (completed && failed) {
                onRejected.accept(error);
            } else if (!completed) {
                catchCallbacks.add(onRejected);
            }
            return this;
        }

        public Object await() throws Exception {
            if (!this.completed) {
                TeaVMBinds.getPromise(promiseHandle).await();
            }
            if (this.failed) {
                throw new ExecutionException("Promise failed with error", this.error);
            }
            return this.result;
        }
    }

    @Override
    public <T> AsyncTask<T> promisify(BiConsumer<Consumer<T>, Consumer<Throwable>> func, AsyncExecutor executor) {
        TeaVMPromise<T> promise = new TeaVMPromise<>();

        if (executor == null) {
            try {
                func.accept(promise::resolve, promise::reject);
            } catch (Throwable e) {
                promise.reject(e);
            }
        } else {
            try {
                AsyncTask<?> submitted = executor.run(() -> {
                    try {
                        func.accept(promise::resolve, promise::reject);
                    } catch (Throwable e) {
                        promise.reject(e);
                    }
                    return null;
                });
                if (submitted != null) {
                    submitted.catchException(promise::reject);
                }
            } catch (Throwable e) {
                promise.reject(e);
            }
        }

        return new AsyncTask<T>() {
            @Override
            public T await() throws Exception {
                return (T) promise.await();
            }

            @Override
            public boolean isDone() {
                return promise.completed;
            }

            @Override
            public boolean isFailed() {
                return promise.failed;
            }

            @Override
            public boolean isSuccess() {
                return promise.completed && !promise.failed;
            }

            @Override
            public <R> AsyncTask<R> then(ThrowableFunction<T, R> func2) {
                return promisify(
                    (res, rej) -> {
                        promise
                            .then(result -> {
                                try {
                                    res.accept(func2.apply(result));
                                } catch (Throwable e) {
                                    rej.accept(e);
                                }
                            })
                            .catchError(rej::accept);
                    },
                    executor
                );
            }

            @Override
            public AsyncTask<T> catchException(Consumer<Throwable> func2) {
                Objects.requireNonNull(func2, "Failure observer required");
                // Like the JVM backend this observes the original task. A failing listener
                // must not prevent other dependants from seeing the rejection and retrying.
                promise.catchError((Throwable error) -> notifyObserver(func2, error));
                return this;
            }

            @Override
            public <R> AsyncTask<R> compose(ThrowableFunction<T, AsyncTask<R>> func2) {
                return promisify(
                    (res, rej) -> {
                        promise
                            .then(result -> {
                                try {
                                    try {
                                        AsyncTask<R> task2 = func2.apply(result);
                                        task2.catchException(exc -> {
                                            rej.accept(exc);
                                        });
                                        task2.then(r -> {
                                            res.accept(r);
                                            return null;
                                        });
                                    } catch (Throwable e) {
                                        rej.accept(e);
                                    }
                                } catch (Throwable e) {
                                    rej.accept(e);
                                }
                            })
                            .catchError(rej::accept);
                    },
                    executor
                );
            }

            @Override
            public void observeCompletion(Consumer<T> success, Consumer<Throwable> failure) {
                Objects.requireNonNull(success, "Success observer required");
                Objects.requireNonNull(failure, "Failure observer required");
                // A close notification must survive shutdown of the task's executor.
                promise.then((T value) -> notifyObserver(success, value));
                promise.catchError((Throwable error) -> notifyObserver(failure, error));
            }

            private <V> void notifyObserver(Consumer<V> observer, V value) {
                try {
                    observer.accept(value);
                } catch (Throwable error) {
                    Logger.getLogger(TeaVMPlatform.class.getName()).log(
                            Level.WARNING, "Completion observer failed", error);
                }
            }

            @Override
            public void cancel() {
                if (!promise.completed) {
                    promise.reject(new CancellationException("Task cancelled"));
                }
            }
        };
    }

    @Override
    public <T> AsyncTask<T> wrapPromise(BiConsumer<Consumer<T>, Consumer<Throwable>> func) {
        return (AsyncTask<T>) promisify(func, null);
    }

    <T> AsyncTask<T> runAsync(Callable<T> task) {
        return defaultExecutor.run(task);
    }

    @Override
    public WebsocketTransport newTransport() {
        return new TeaVMWebsocketTransport(this);
    }

    @Override
    public <T> Queue<T> newConcurrentQueue(Class<T> claz) {
        return new LinkedBlockingDeque<T>();
    }

    @Override
    public AsyncTask<String> schnorrSignAsync(String data, byte privKey[]) {
        return runAsync(() -> schnorrSign(data, privKey));
    }

    @Override
    public AsyncTask<String> schnorrSignAsync(String data, ByteBuffer privKey) {
        return runAsync(() -> schnorrSign(data, privKey));
    }

    @Override
    public AsyncTask<Boolean> schnorrVerifyAsync(String data, String sign, byte pubKey[]) {
        return runAsync(() -> schnorrVerify(data, sign, pubKey));
    }

    @Override
    public AsyncTask<Boolean> schnorrVerifyAsync(String data, String sign, ByteBuffer pubKey) {
        return runAsync(() -> schnorrVerify(data, sign, pubKey));
    }

    @Override
    public Executor getExecutor(Object hint, boolean compute, int minThreads, int maxThreads) {
        // Browser threads cooperate on one event loop. Never run the task inline.
        validateExecutorBounds(minThreads, maxThreads);
        if (maxThreads == -1) return namedExecutor(hint, defaultExecutor::execute);
        // There are no native threads to reserve. Bound the number of logical
        // jobs in flight, including jobs suspended by an asynchronous await.
        Executor executor = limitedExecutors.computeIfAbsent(maxThreads, limit -> new Executor() {
            private final ArrayDeque<Runnable> waiting = new ArrayDeque<>();
            private int active;

            @Override
            public void execute(Runnable task) {
                Objects.requireNonNull(task);
                if (active == limit) {
                    if (waiting.size() >= 1024) throw new RejectedExecutionException("Executor queue full");
                    waiting.addLast(task);
                    return;
                }
                active++;
                defaultExecutor.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        active--;
                        if (!waiting.isEmpty()) execute(waiting.removeFirst());
                    }
                });
            }
        });
        return namedExecutor(hint, executor);
    }

    @Override
    public AsyncExecutor newAsyncExecutor(Object hint) {
        return new TeaVMAsyncExecutor(this);
    }

    @Override
    public void setClipboardContent(String data) {
        TeaVMBinds.setClipboardContent(data);
    }

    @Override
    public AsyncTask<String> getClipboardContent() {
        return defaultExecutor.run(() -> TeaVMBinds.getClipboardContentPromise().await().stringValue());
    }

    @Override
    public AsyncTask<NGEHttpResponse> httpRequest(
        String method,
        String inurl,
        byte[] body,
        Duration timeout,
        Map<String, String> headers
    ) {
        String url = NGEUtils.safeURI(inurl).toString();

        String reqHeaders = headers != null ? toJSON(headers) : null;

        byte[] reqBody = body != null ? body : new byte[0];
        int timeoutMs = (int) ((timeout != null ? timeout : HTTP_TIMEOUT).toMillis());

        return defaultExecutor.run(() ->
            toHttpResponse(TeaVMBinds.fetchPromise(method, url, reqHeaders, reqBody, timeoutMs).await())
        );
    }

    @Override
    public AsyncTask<NGEHttpResponse> httpRequest(
        String method,
        String inurl,
        ByteBuffer body,
        Duration timeout,
        Map<String, String> headers
    ) {
        String url = NGEUtils.safeURI(inurl).toString();
        String reqHeaders = headers != null ? toJSON(headers) : null;
        ByteBuffer reqBody = body != null ? directInput(body) : directInput(ByteBuffer.allocate(0));
        int timeoutMs = (int) ((timeout != null ? timeout : HTTP_TIMEOUT).toMillis());

        return defaultExecutor.run(() ->
            toHttpResponse(TeaVMBinds.fetchBufferPromise(method, url, reqHeaders, reqBody, timeoutMs).await())
        );
    }

    @Override
    public AsyncTask<NGEHttpResponseStream> httpRequestStream(
        String method,
        String inurl,
        byte[] body,
        Duration timeout,
        Map<String, String> headers
    ) {
        String url = NGEUtils.safeURI(inurl).toString();

        String reqHeaders = headers != null ? toJSON(headers) : null;

        byte[] reqBody = body != null ? body : new byte[0];
        int timeoutMs = (int) ((timeout != null ? timeout : HTTP_TIMEOUT).toMillis());

        return wrapPromise((resolve, reject) ->
            TeaVMBinds.fetchStreamAsync(
                method,
                url,
                reqHeaders,
                reqBody,
                timeoutMs,
                (statusCode, responseHeaders, responseBody) -> {
                    try {
                        Map<String, List<String>> normalizedHeaders = normalizeHttpHeaders(responseHeaders);
                        boolean success = statusCode >= 200 && statusCode < 300;
                        resolve.accept(
                            new NGEHttpResponseStream(
                                statusCode,
                                normalizedHeaders,
                                new TeaVMReadableStreamWrapperInputStream(responseBody),
                                success
                            )
                        );
                    } catch (Throwable error) {
                        reject.accept(error);
                    }
                },
                error -> reject.accept(new RuntimeException(error.stringValue()))
            )
        );
    }

    @Override
    public RTCTransport newRTCTransport(Duration p2pAttemptTimeout, String connId, Collection<String> stunServers) {
        TeaVMRTCTransport transport = new TeaVMRTCTransport();
        transport.start(p2pAttemptTimeout, newAsyncExecutor(TeaVMRTCTransport.class), connId, stunServers);
        return transport;
    }

    @Override
    public void openInWebBrowser(String url) {
        TeaVMBinds.openURL(url);
    }

    @Override
    public byte[] scrypt(byte[] P, byte[] S, int N, int r, int p2, int dkLen) {
        ByteBuffer derived = scrypt(directInput(ByteBuffer.wrap(P)), directInput(ByteBuffer.wrap(S)), N, r, p2, dkLen);
        byte[] result = new byte[derived.remaining()];
        derived.get(result);
        return result;
    }

    @Override
    public ByteBuffer scrypt(ByteBuffer password, ByteBuffer salt, int n, int r, int p, int dkLen) {
        ByteBuffer output = allocateOutput(dkLen);
        int written = TeaVMBinds
            .scryptBufferPromise(directInput(password), directInput(salt), n, r, p, dkLen, output)
            .await()
            .intValue();
        return finishOutput(output, written);
    }

    @Override
    public byte[] xchacha20poly1305(byte[] key, byte[] nonce, byte[] data, byte[] associatedData, boolean forEncryption) {
        return TeaVMBinds.xchacha20poly1305(key, nonce, data, associatedData, forEncryption);
    }

    @Override
    public ByteBuffer xchacha20poly1305(
        ByteBuffer key,
        ByteBuffer nonce,
        ByteBuffer data,
        ByteBuffer associatedData,
        boolean forEncryption
    ) {
        ByteBuffer input = directInput(data);
        int capacity = forEncryption ? Math.addExact(input.remaining(), 16) : input.remaining();
        ByteBuffer output = allocateOutput(capacity);
        return finishOutput(
            output,
            TeaVMBinds.xchacha20poly1305Buffer(
                directInput(key),
                directInput(nonce),
                input,
                directInput(associatedData),
                forEncryption,
                output
            )
        );
    }

    @Override
    public String nfkc(String str) {
        return TeaVMBinds.nfkc(str);
    }

    @Override
    public VStore getDataStore(String appName, String storeName) {
        return new VStore(new IndexedDbVStore(appName + "-data-" + storeName));
    }

    @Override
    public VStore getCacheStore(String appName, String cacheName) {
        return new VStore(new IndexedDbVStore(appName + "-cache-" + cacheName));
    }

    @Override
    public Runnable registerFinalizer(Object obj, Runnable finalizer) {
        Cleaner.Cleanable cleanable = CLEANER.register(obj, finalizer);
        return cleanable::clean;
    }

    @Override
    public InputStream openResource(String resourceName) throws IOException {
        if (!TeaVMBinds.hasBundledResource(resourceName)) {
            throw new IOException("Resource not found: " + resourceName);
        }
        byte[] data = TeaVMBinds.getBundledResource(resourceName);
        if (data == null) {
            throw new IOException("Resource not found: " + resourceName);
        }
        ByteArrayInputStream inputStream = new ByteArrayInputStream(data);
        return inputStream;
    }

    @Override
    public byte[] aes256cbc(byte[] key, byte[] iv, byte[] data, boolean forEncryption) {
        return TeaVMBinds.aes256cbc(key, iv, data, forEncryption);
    }

    @Override
    public ByteBuffer aes256cbc(ByteBuffer key, ByteBuffer iv, ByteBuffer data, boolean forEncryption) {
        ByteBuffer input = directInput(data);
        int capacity = forEncryption ? Math.addExact(input.remaining(), 16) : input.remaining();
        ByteBuffer output = allocateOutput(capacity);
        return finishOutput(
            output,
            TeaVMBinds.aes256cbcBuffer(directInput(key), directInput(iv), input, forEncryption, output)
        );
    }

    @Override
    public String getPlatformName() {
        String backend = PlatformDetector.isWebAssemblyGC() ? "TeaVM Wasm GC" : "TeaVM JavaScript";
        return backend + " (" + TeaVMBinds.getRuntimeName() + ")";
    }

    private static ByteBuffer allocateOutput(int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must be non-negative");
        }
        return allocator.malloc(Math.max(1, capacity));
    }

    private NGEHttpResponse toHttpResponse(TeaVMHttpResponse response) {
        int statusCode = response.getStatus();
        Map<String, List<String>> headers = normalizeHttpHeaders(response.getHeaders());
        byte[] body = readHttpResponseBody(response, this);
        return new NGEHttpResponse(statusCode, headers, body, statusCode >= 200 && statusCode < 300);
    }

    static byte[] readHttpResponseBody(TeaVMHttpResponse response, NGEPlatform platform) {
        if (!PlatformDetector.isWebAssemblyGC()) {
            byte[] body = response.getBody();
            if (body == null) {
                return new byte[0];
            }
            if (!platform.getMemoryLimits().checkForData(body.length)) {
                throw new IllegalArgumentException("Response body exceeds buffer limits");
            }
            return body;
        }

        int length = TeaVMBinds.httpResponseBodyLength(response);
        if (!platform.getMemoryLimits().checkForData(length)) {
            throw new IllegalArgumentException("Response body exceeds buffer limits");
        }
        ByteBuffer directBody = allocateOutput(length);
        finishOutput(directBody, TeaVMBinds.copyHttpResponseBody(response, directBody));
        byte[] body = new byte[directBody.remaining()];
        directBody.get(body);
        return body;
    }

    // @JSBuffer exposes capacity, not position/limit. Share direct storage and
    // copy only heap inputs, always exposing exactly the remaining bytes.
    static ByteBuffer directInput(ByteBuffer input) {
        if (input == null) {
            throw new NullPointerException("input");
        }
        ByteBuffer view = input.slice();
        if (view.isDirect()) {
            return view;
        }

        ByteBuffer direct = allocateOutput(view.remaining());
        direct.limit(view.remaining());
        direct.put(view);
        direct.flip();
        // The allocator reserves at least one byte even for empty input.
        return direct.slice();
    }

    private static ByteBuffer finishOutput(ByteBuffer output, int length) {
        if (length < 0 || length > output.capacity()) {
            throw new IllegalStateException(
                "Native operation returned invalid output length " + length + " for capacity " + output.capacity()
            );
        }
        output.position(0);
        output.limit(length);
        return output;
    }

    @Override
    public void callFunction(String function, Object args, Consumer<Object> res, Consumer<Throwable> rej) {
        Map<String, Object> argsMap = new LinkedHashMap<>();
        argsMap.put("args", args);
        defaultExecutor
            .run(() -> {
                String json = TeaVMBinds.callFunctionPromise(function, toJSON(argsMap)).await().stringValue();
                Map<String, Object> result = fromJSON(json, Map.class);
                return result.get("result");
            })
            .then(result -> {
                res.accept(result);
                return null;
            })
            .catchException(rej);
    }

    @Override
    public void canCallFunction(String function, Consumer<Boolean> res) {
        defaultExecutor
            .run(() -> TeaVMBinds.canCallFunctionPromise(function).await().booleanValue())
            .then(canCall -> {
                res.accept(canCall);
                return null;
            })
            .catchException(error -> {
                res.accept(false);
            });
    }

    @Override
    public void runInThread(Thread thread, Consumer<Runnable> enqueue, Runnable action) {
        enqueue.accept(action);
    }

    public void panic(String err) {
        System.err.println("PANIC: " + err);
        TeaVMBinds.panic(err);
        throw new RuntimeException("PANIC: " + err);
    }
}
