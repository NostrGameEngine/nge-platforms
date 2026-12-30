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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Cleaner;
import java.lang.ref.Cleaner.Cleanable;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.Mac;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.crypto.BufferedBlockCipher;
import org.bouncycastle.crypto.CipherParameters;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.engines.ChaCha7539Engine;
import org.bouncycastle.crypto.generators.SCrypt;
import org.bouncycastle.crypto.modes.CBCBlockCipher;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.paddings.PKCS7Padding;
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.ParametersWithIV;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.signers.HMacDSAKCalculator;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECParameterSpec;
import org.bouncycastle.math.ec.ECAlgorithms;
import org.bouncycastle.math.ec.ECPoint;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.BrowserInterceptor;
import org.ngengine.platform.FailedToSignException;
import org.ngengine.platform.NGEAllocator;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;
import org.ngengine.platform.SafeFlag;
import org.ngengine.platform.SchnorrSigner;
import org.ngengine.platform.ThrowableFunction;
import org.ngengine.platform.VStore;
import org.ngengine.platform.json.JavaScriptJSON;
import org.ngengine.platform.secp256k1.Secp256k1RecoverableSignature;
import org.ngengine.platform.transport.NGEHttpResponse;
import org.ngengine.platform.transport.NGEHttpResponseStream;
import org.ngengine.platform.transport.RTCTransport;
import org.ngengine.platform.transport.WebsocketTransport;

// thread-safe
public class JVMAsyncPlatform extends NGEPlatform {
    static {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        }
    }

    private static final NGEAllocator allocator = new JVMNGEAllocator();

    @Override
    public NGEAllocator getNativeAllocator() {
        return allocator;
    }

    private static final Logger logger = Logger.getLogger(JVMAsyncPlatform.class.getName());

    /**
     * Created on first use so a Native Image build cannot snapshot an RNG
     * instance (and its seed/state) into the image heap.
     */
    private static final class SecureRandomHolder {

        private static final SecureRandom INSTANCE = newSecureRandom();
    }

    private static final byte EMPTY32[] = new byte[32];
    private static final byte EMPTY0[] = new byte[0];
    private static final BigInteger ONE = BigInteger.ONE;
    private static final int MAX_HTTP_REDIRECTS = 5;
    private static final long MAX_HTTP_BUFFERED_RESPONSE_BYTES = 10L * 1024L * 1024L;

    public static SecureRandom newSecureRandom() {
        try {
            return SecureRandom.getInstanceStrong();
        } catch (NoSuchAlgorithmException e) {
            panicImpl("No strong secure random available: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    static SecureRandom getSecureRandom() {
        return SecureRandomHolder.INSTANCE;
    }

    // used for unit tests
    private static final SafeFlag _NO_AUX_RANDOM = new SafeFlag(false);

    ///
    ///

    private static final class Context {

        MessageDigest sha256;
        Gson json;
        ECParameterSpec secp256k1;

        Context() throws NoSuchAlgorithmException, NoSuchPaddingException {
            sha256 = MessageDigest.getInstance("SHA-256");
            json = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
            secp256k1 = ECNamedCurveTable.getParameterSpec("secp256k1");
        }
    }

    private static final ThreadLocal<Context> context = ThreadLocal.withInitial(() -> {
        try {
            return new Context();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    });

    @Override
    public byte[] randomBytes(int n) {
        try {
            if (!getMemoryLimits().checkForRandomData(n)) throw new IllegalArgumentException("Input exceeds buffer limits");

            SecureRandom random = getSecureRandom();
            synchronized (random) {
                byte[] bytes = new byte[n];
                random.nextBytes(bytes);
                return bytes;
            }
        } catch (Exception e) {
            panic("Failed to generate random bytes: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    @Override
    public byte[] generatePrivateKey() {
        try {
            return Schnorr.generatePrivateKey(getSecureRandom());
        } catch (Exception e) {
            panic("Failed to generate private key: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    @Override
    public byte[] genPubKey(byte[] secKey) {
        if (!getMemoryLimits().checkForData(secKey.length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        return Schnorr.genPubKey(secKey);
    }

    @Override
    public String sha256(String data) {
        if (!getMemoryLimits().checkForData(data.length() * 2)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        return NGEUtils.bytesToHex(sha256(bytes));
    }

    @Override
    public byte[] sha256(byte data[]) {
        if (!getMemoryLimits().checkForData(data.length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        Context ctx = context.get();
        MessageDigest digest = ctx.sha256;
        byte[] hash = digest.digest(data);
        return hash;
    }

    @Override
    public ByteBuffer sha256(ByteBuffer data) {
        if (data == null) throw new NullPointerException("data");
        if (!getMemoryLimits().checkForData(data.remaining())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        MessageDigest digest = context.get().sha256;
        digest.reset();
        digest.update(data.duplicate());
        return wrapBinaryResult(digest.digest());
    }

    @Override
    public String toJSON(Collection obj) {
        return JavaScriptJSON.stringify(obj);
    }

    @Override
    public String toJSON(Map obj) {
        return JavaScriptJSON.stringify(obj);
    }

    @Override
    public boolean supportsMinimalJSONEscaping() {
        return true;
    }

    @Override
    public <T> T fromJSON(String json, Class<T> claz) {
        if (!getMemoryLimits().checkForJSON(json.length())) throw new IllegalArgumentException("Input exceeds buffer limits");

        Context ctx = context.get();
        T parsed = ctx.json.fromJson(json, claz);
        Object ordered = JavaScriptJSON.orderedCopy(parsed);
        return claz.isInstance(ordered) ? claz.cast(ordered) : parsed;
    }

    @Override
    public String schnorrSign(String data, byte priv[]) throws FailedToSignException {
        return schnorrSign(data, priv, null);
    }

    private String schnorrSign(String data, byte[] priv, Point publicPoint) throws FailedToSignException {
        if (!getMemoryLimits().checkForData(data.length() * 2)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!getMemoryLimits().checkForKeys(priv.length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        byte dataB[] = NGEUtils.hexToByteArray(data);
        byte sigB[] = Schnorr.sign(dataB, priv, _NO_AUX_RANDOM.get() ? null : randomBytes(32), publicPoint);
        String sig = NGEUtils.bytesToHex(sigB);
        return sig;
    }

    @Override
    public SchnorrSigner createSchnorrSigner(Supplier<ByteBuffer> privateKey) {
        Objects.requireNonNull(privateKey, "privateKey");
        byte[] key = copyRemaining(privateKey.get());
        final Point publicPoint;
        try {
            if (!getMemoryLimits().checkForKeys(key.length)) {
                throw new IllegalArgumentException("Input exceeds buffer limits");
            }
            publicPoint = Schnorr.preparePublicPoint(key);
            if (publicPoint == null) throw new IllegalArgumentException("Invalid Schnorr private key");
            // Populate the public encoding before the context is shared. The
            // cache is then read-only throughout concurrent signing requests.
            publicPoint.toBytes();
        } finally {
            Arrays.fill(key, (byte) 0);
        }

        // Only public state is retained. Read the key again for each signature;
        // the supplier can reject access after its owner destroys the key.
        return data -> {
            byte[] signingKey = copyRemaining(privateKey.get());
            return wrapPromise((res, rej) -> {
                try {
                    CompletableFuture.runAsync(() -> {
                        try {
                            res.accept(schnorrSign(data, signingKey, publicPoint));
                        } catch (Exception e) {
                            rej.accept(e);
                        } finally {
                            Arrays.fill(signingKey, (byte) 0);
                        }
                    });
                } catch (RuntimeException e) {
                    Arrays.fill(signingKey, (byte) 0);
                    rej.accept(e);
                }
            });
        };
    }

    @Override
    public boolean schnorrVerify(String data, String sign, byte pub[]) {
        if (!getMemoryLimits().checkForData(data.length() * 2)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!getMemoryLimits().checkForKeys(sign.length() * 2)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!getMemoryLimits().checkForKeys(pub.length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        byte dataB[] = NGEUtils.hexToByteArray(data);
        byte sig[] = NGEUtils.hexToByteArray(sign);
        return Schnorr.verify(dataB, pub, sig);
    }

    @Override
    public byte[] secp256k1SharedSecret(byte[] privKey, byte[] pubKey) {
        if (!secp256k1PrivateKeyVerify(privKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 private key");
        }
        if (!secp256k1PublicKeyVerify(pubKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 public key");
        }
        if (!getMemoryLimits().checkForKeys(pubKey.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForKeys(privKey.length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        Context ctx = context.get();
        ECParameterSpec ecSpec = ctx.secp256k1;
        ECPoint point = ecSpec.getCurve().decodePoint(pubKey).normalize();
        BigInteger d = new BigInteger(1, privKey);
        ECPoint sharedPoint = point.multiply(d).normalize();
        if (sharedPoint.isInfinity()) {
            throw new IllegalArgumentException("Invalid secp256k1 shared point");
        }
        return sharedPoint.getEncoded(false);
    }

    @Override
    public boolean secp256k1PrivateKeyVerify(byte[] privateKey) {
        if (privateKey == null || privateKey.length != 32) {
            return false;
        }
        if (!getMemoryLimits().checkForKeys(privateKey.length)) {
            return false;
        }

        BigInteger d = new BigInteger(1, privateKey);
        BigInteger n = context.get().secp256k1.getN();
        return d.compareTo(ONE) >= 0 && d.compareTo(n) < 0;
    }

    @Override
    public boolean secp256k1PublicKeyVerify(byte[] publicKey) {
        if (publicKey == null || !(publicKey.length == 33 || publicKey.length == 65)) {
            return false;
        }
        if (!getMemoryLimits().checkForKeys(publicKey.length)) {
            return false;
        }

        try {
            ECParameterSpec ecSpec = context.get().secp256k1;
            ECPoint point = ecSpec.getCurve().decodePoint(publicKey).normalize();
            return !point.isInfinity() && point.isValid();
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public byte[] secp256k1PublicKeyCreate(byte[] privateKey, boolean compressed) {
        if (privateKey == null) {
            throw new IllegalArgumentException("privateKey is required");
        }
        if (!getMemoryLimits().checkForKeys(privateKey.length)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!secp256k1PrivateKeyVerify(privateKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 private key");
        }

        ECParameterSpec ecSpec = context.get().secp256k1;
        BigInteger d = new BigInteger(1, privateKey);
        ECPoint point = ecSpec.getG().multiply(d).normalize();
        return point.getEncoded(compressed);
    }

    @Override
    public Secp256k1RecoverableSignature secp256k1SignRecoverable(byte[] hash32, byte[] privateKey) {
        if (hash32 == null || hash32.length != 32) {
            throw new IllegalArgumentException("hash32 must be exactly 32 bytes");
        }
        if (privateKey == null) {
            throw new IllegalArgumentException("privateKey is required");
        }
        if (!getMemoryLimits().checkForData(hash32.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForKeys(privateKey.length)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!secp256k1PrivateKeyVerify(privateKey)) {
            throw new IllegalArgumentException("Invalid secp256k1 private key");
        }

        ECParameterSpec ecSpec = context.get().secp256k1;
        BigInteger n = ecSpec.getN();
        BigInteger halfN = n.shiftRight(1);
        BigInteger d = new BigInteger(1, privateKey);

        ECDomainParameters domain = new ECDomainParameters(ecSpec.getCurve(), ecSpec.getG(), n, ecSpec.getH());
        ECDSASigner signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest()));
        signer.init(true, new ECPrivateKeyParameters(d, domain));

        BigInteger[] rs = signer.generateSignature(hash32);
        BigInteger r = rs[0];
        BigInteger s = rs[1];
        if (s.compareTo(halfN) > 0) {
            s = n.subtract(s);
        }

        byte[] signature64 = new byte[64];
        System.arraycopy(Util.bytesFromBigInteger(r), 0, signature64, 0, 32);
        System.arraycopy(Util.bytesFromBigInteger(s), 0, signature64, 32, 32);

        ECPoint expectedPub = ecSpec.getG().multiply(d).normalize();
        for (int recoveryId = 0; recoveryId < 4; recoveryId++) {
            ECPoint recovered = recoverPublicPoint(ecSpec, hash32, r, s, recoveryId);
            if (recovered != null && recovered.normalize().equals(expectedPub)) {
                return new Secp256k1RecoverableSignature(signature64, recoveryId);
            }
        }

        throw new IllegalArgumentException("Failed to derive recoveryId for signature");
    }

    @Override
    public byte[] secp256k1RecoverPublicKey(byte[] hash32, byte[] signature64, int recoveryId, boolean compressed) {
        if (hash32 == null || hash32.length != 32) {
            throw new IllegalArgumentException("hash32 must be exactly 32 bytes");
        }
        if (signature64 == null || signature64.length != 64) {
            throw new IllegalArgumentException("signature64 must be exactly 64 bytes");
        }
        if (recoveryId < 0 || recoveryId > 3) {
            throw new IllegalArgumentException("recoveryId must be in [0..3]");
        }
        if (!getMemoryLimits().checkForData(hash32.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForKeys(signature64.length)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        BigInteger r = new BigInteger(1, Arrays.copyOfRange(signature64, 0, 32));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(signature64, 32, 64));
        ECParameterSpec ecSpec = context.get().secp256k1;
        BigInteger n = ecSpec.getN();
        if (r.compareTo(ONE) < 0 || r.compareTo(n) >= 0 || s.compareTo(ONE) < 0 || s.compareTo(n) >= 0) {
            throw new IllegalArgumentException("Invalid ECDSA signature values");
        }

        ECPoint recovered = recoverPublicPoint(ecSpec, hash32, r, s, recoveryId);
        if (recovered == null || recovered.isInfinity()) {
            throw new IllegalArgumentException("Public key recovery failed");
        }
        return recovered.normalize().getEncoded(compressed);
    }

    private ECPoint recoverPublicPoint(ECParameterSpec ecSpec, byte[] hash32, BigInteger r, BigInteger s, int recoveryId) {
        BigInteger n = ecSpec.getN();
        BigInteger i = BigInteger.valueOf(recoveryId / 2L);
        BigInteger x = r.add(i.multiply(n));

        BigInteger p = ecSpec.getCurve().getField().getCharacteristic();
        if (x.compareTo(p) >= 0) {
            return null;
        }

        byte[] compEnc = new byte[33];
        compEnc[0] = (byte) ((recoveryId & 1) == 1 ? 0x03 : 0x02);
        System.arraycopy(Util.bytesFromBigInteger(x), 0, compEnc, 1, 32);

        ECPoint R;
        try {
            R = ecSpec.getCurve().decodePoint(compEnc).normalize();
        } catch (Exception e) {
            return null;
        }

        if (!R.multiply(n).isInfinity()) {
            return null;
        }

        BigInteger e = new BigInteger(1, hash32).mod(n);
        BigInteger rInv = r.modInverse(n);
        BigInteger srInv = s.multiply(rInv).mod(n);
        BigInteger eNegRInv = n.subtract(e).multiply(rInv).mod(n);
        ECPoint q = ECAlgorithms.sumOfTwoMultiplies(ecSpec.getG(), eNegRInv, R, srInv);
        return q.isInfinity() ? null : q;
    }

    @Override
    public byte[] hmac(byte[] key, byte[] data1, byte[] data2) {
        try {
            if (!getMemoryLimits().checkForKeys(key.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
            if (!getMemoryLimits().checkForData(data1.length)) throw new IllegalArgumentException(
                "Input exceeds buffer limits"
            );
            if (data2 != null && !getMemoryLimits().checkForData(data2.length)) throw new IllegalArgumentException(
                "Input exceeds buffer limits"
            );

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(data1, 0, data1.length);
            if (data2 != null) {
                mac.update(data2, 0, data2.length);
            }
            return mac.doFinal();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public ByteBuffer hmac(ByteBuffer key, ByteBuffer data1, ByteBuffer data2) {
        if (key == null) throw new NullPointerException("key");
        if (data1 == null) throw new NullPointerException("data1");
        if (!getMemoryLimits().checkForKeys(key.remaining())) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(data1.remaining())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (data2 != null && !getMemoryLimits().checkForData(data2.remaining())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(copyRemaining(key), "HmacSHA256"));
            mac.update(data1.duplicate());
            if (data2 != null) {
                mac.update(data2.duplicate());
            }
            return wrapBinaryResult(mac.doFinal());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public byte[] hkdf_extract(byte[] salt, byte[] ikm) {
        if (!getMemoryLimits().checkForData(ikm.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (salt != null && !getMemoryLimits().checkForData(salt.length)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        assert NGEUtils.allZeroes(EMPTY32);
        if (salt == null || salt.length == 0) salt = EMPTY32;
        return hmac(salt, ikm, null);
    }

    @Override
    public byte[] hkdf_expand(byte[] prk, byte[] info, int length) {
        if (!getMemoryLimits().checkForData(prk.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (info != null && !getMemoryLimits().checkForData(info.length)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!getMemoryLimits().checkForData(length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        try {
            int hashLen = 32; // SHA-256 output length

            if (length > 255 * hashLen) {
                throw new IllegalArgumentException("Length should be <= 255*HashLen");
            }

            int blocks = (int) Math.ceil((double) length / hashLen);

            if (info == null) {
                info = EMPTY0; // empty buffer
            }

            byte[] okm = new byte[blocks * hashLen];
            byte[] t = EMPTY0; // T(0) = empty string (zero length)
            byte[] counter = new byte[1]; // single byte counter

            // Use existing hmac functionality
            for (int i = 0; i < blocks; i++) {
                assert EMPTY0.length == 0;

                counter[0] = (byte) (i + 1); // N = counter + 1

                // T(N) = HMAC-Hash(PRK, T(N-1) | info | N)
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(prk, "HmacSHA256"));

                // Concatenate T(N-1) + info + counter
                byte[] combined = new byte[t.length + info.length + counter.length];
                System.arraycopy(t, 0, combined, 0, t.length);
                System.arraycopy(info, 0, combined, t.length, info.length);
                System.arraycopy(counter, 0, combined, t.length + info.length, counter.length);

                t = mac.doFinal(combined);
                System.arraycopy(t, 0, okm, hashLen * i, hashLen);
            }

            return Arrays.copyOf(okm, length);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public String base64encode(byte[] data) {
        if (!getMemoryLimits().checkForBase64(data.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        return Base64.getEncoder().encodeToString(data);
    }

    @Override
    public byte[] base64decode(String data) {
        if (!getMemoryLimits().checkForBase64(data.length() * 2)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        try {
            return Base64.getDecoder().decode(data);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid base64 " + e.getMessage());
        }
    }

    @Override
    public byte[] chacha20(byte[] key, byte[] nonce, byte[] padded, boolean forEncryption) {
        if (key == null || key.length != 32) throw new IllegalArgumentException("ChaCha20 key must be 32 bytes");
        if (nonce == null || nonce.length != 12) throw new IllegalArgumentException("ChaCha20 nonce must be 12 bytes");
        if (!getMemoryLimits().checkForKeys(key.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForKeys(nonce.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(padded.length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        try {
            ChaCha7539Engine engine = new ChaCha7539Engine();
            ParametersWithIV params = new ParametersWithIV(new KeyParameter(key), nonce);
            engine.init(forEncryption, params);

            byte[] out = new byte[padded.length];
            int n = engine.processBytes(padded, 0, padded.length, out, 0);
            if (n != out.length) {
                return Arrays.copyOf(out, n);
            }
            return out;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public byte[] xchacha20poly1305(byte[] key, byte[] nonce24, byte[] data, byte[] associatedData, boolean forEncryption) {
        if (!getMemoryLimits().checkForKeys(key.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForKeys(nonce24.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(data.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (
            associatedData != null && !getMemoryLimits().checkForData(associatedData.length)
        ) throw new IllegalArgumentException("Input exceeds buffer limits");

        try {
            if (key.length != 32) {
                throw new IllegalArgumentException("Key must be 32 bytes");
            }
            if (nonce24.length != 24) {
                throw new IllegalArgumentException("Nonce must be 24 bytes for XChaCha20");
            }

            byte[] subKey = Util.hchacha20(key, Arrays.copyOfRange(nonce24, 0, 16));

            byte[] chachaNonce = new byte[12];
            System.arraycopy(nonce24, 16, chachaNonce, 4, 8);

            CipherParameters params = new AEADParameters(new KeyParameter(subKey), 128, chachaNonce, associatedData);

            ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
            cipher.init(forEncryption, params);
            byte[] out = new byte[cipher.getOutputSize(data.length)];
            int len = cipher.processBytes(data, 0, data.length, out, 0);
            cipher.doFinal(out, len);
            return out;
        } catch (InvalidCipherTextException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public WebsocketTransport newTransport() {
        return new JVMWebsocketTransport(this, executor);
    }

    @Override
    public <T> AsyncTask<T> promisify(BiConsumer<Consumer<T>, Consumer<Throwable>> func, AsyncExecutor executor) {
        CompletableFuture<T> fut = new CompletableFuture<>();
        if (executor != null && executor instanceof VtExecutor) {
            try {
                ((VtExecutor) executor).executor.submit(() -> {
                        try {
                            func.accept(
                                r -> {
                                    fut.complete(r);
                                },
                                err -> {
                                    fut.completeExceptionally(err);
                                }
                            );
                        } catch (Throwable e) {
                            fut.completeExceptionally(e);
                        }
                    });
            } catch (RejectedExecutionException e) {
                fut.completeExceptionally(e);
            }
        } else {
            try {
                func.accept(
                    r -> {
                        fut.complete(r);
                    },
                    err -> {
                        fut.completeExceptionally(err);
                    }
                );
            } catch (Throwable e) {
                fut.completeExceptionally(e);
            }
        }
        return new AsyncTask<T>() {
            private volatile boolean cancelled = false;

            private Throwable normalize(Throwable throwable) {
                Throwable current = throwable;
                while (current instanceof CompletionException || current instanceof ExecutionException) {
                    if (current.getCause() == null) {
                        break;
                    }
                    current = current.getCause();
                }
                return current;
            }

            @Override
            public T await() throws Exception {
                try {
                    return fut.get();
                } catch (Exception e) {
                    if (e instanceof ExecutionException) {
                        ExecutionException excEx = (ExecutionException) e;
                        Throwable cause = excEx.getCause();
                        if (cause != null && cause instanceof Exception) {
                            throw (Exception) cause;
                        } else {
                            throw excEx;
                        }
                    } else {
                        throw e;
                    }
                }
            }

            @Override
            public boolean isDone() {
                return fut.isDone();
            }

            @Override
            public boolean isFailed() {
                return fut.isDone() && (fut.isCompletedExceptionally() || fut.isCancelled());
            }

            @Override
            public boolean isSuccess() {
                return fut.isDone() && !fut.isCompletedExceptionally() && !fut.isCancelled();
            }

            @Override
            public <R> AsyncTask<R> then(ThrowableFunction<T, R> func2) {
                return promisify(
                    (res, rej) -> {
                        if (executor != null && executor instanceof VtExecutor) {
                            fut.handleAsync(
                                (result, exception) -> {
                                    if (exception != null) {
                                        rej.accept(normalize(exception));
                                        return null;
                                    }

                                    try {
                                        res.accept(func2.apply(result));
                                    } catch (Throwable e) {
                                        rej.accept(e);
                                    }
                                    return null;
                                },
                                ((VtExecutor) executor).executor
                            );
                        } else {
                            fut.handle((result, exception) -> {
                                if (exception != null) {
                                    rej.accept(normalize(exception));
                                    return null;
                                }

                                try {
                                    res.accept(func2.apply(result));
                                } catch (Throwable e) {
                                    rej.accept(e);
                                }
                                return null;
                            });
                        }
                    },
                    executor
                );
            }

            @Override
            public <R> AsyncTask<R> compose(ThrowableFunction<T, AsyncTask<R>> func2) {
                return promisify(
                    (res, rej) -> {
                        if (executor != null && executor instanceof VtExecutor) {
                            fut.handleAsync(
                                (result, exception) -> {
                                    if (exception != null) {
                                        rej.accept(normalize(exception));
                                        return null;
                                    }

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
                                    return null;
                                },
                                ((VtExecutor) executor).executor
                            );
                        } else {
                            fut.handle((result, exception) -> {
                                if (exception != null) {
                                    rej.accept(normalize(exception));
                                    return null;
                                }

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
                                return null;
                            });
                        }
                    },
                    executor
                );
            }

            @Override
            public AsyncTask<T> catchException(Consumer<Throwable> func2) {
                // synchronized (fut) {
                if (executor != null && executor instanceof VtExecutor) {
                    fut.handleAsync(
                        (result, exception) -> {
                            if (exception != null) {
                                func2.accept(normalize(exception));
                            }
                            return null;
                        },
                        ((VtExecutor) executor).executor
                    );
                } else {
                    fut.handle((result, exception) -> {
                        if (exception != null) {
                            func2.accept(normalize(exception));
                        }
                        return null;
                    });
                }
                // }
                return this;
            }

            @Override
            public void observeCompletion(Consumer<T> success, Consumer<Throwable> failure) {
                Objects.requireNonNull(success, "Success observer required");
                Objects.requireNonNull(failure, "Failure observer required");
                // Direct observation must survive rejection/shutdown of this task's executor.
                fut.whenComplete((result, exception) -> {
                    if (exception == null) success.accept(result);
                    else failure.accept(normalize(exception));
                });
            }

            @Override
            public void cancel() {
                if (cancelled) {
                    return;
                }
                cancelled = true;
                fut.cancel(true);
            }
        };
    }

    @Override
    public <T> AsyncTask<T> wrapPromise(BiConsumer<Consumer<T>, Consumer<Throwable>> func) {
        return (AsyncTask<T>) promisify(func, null);
    }

    protected ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(3);
    private final List<Runnable> beforeShutdown = new ArrayList<>();
    private boolean shutdownStarted;

    /**
     * Registers application cleanup that requires the platform executor or
     * WebSocket client. Callbacks run in registration order on a daemon thread
     * with a shared three-second budget. Honor interruption and bound blocking calls.
     * Run the returned action to unregister before shutdown begins.
     */
    public Runnable registerBeforeShutdown(Runnable cleanup) {
        Runnable registered = Objects.requireNonNull(cleanup)::run;
        synchronized (beforeShutdown) {
            if (shutdownStarted) {
                throw new IllegalStateException("Platform shutdown has started");
            }
            beforeShutdown.add(registered);
        }
        return () -> {
            synchronized (beforeShutdown) {
                beforeShutdown.remove(registered);
            }
        };
    }

    void shutdown() {
        List<Runnable> callbacks;
        synchronized (beforeShutdown) {
            if (shutdownStarted) return;
            shutdownStarted = true;
            callbacks = List.copyOf(beforeShutdown);
            beforeShutdown.clear();
        }

        try {
            if (callbacks.isEmpty()) return;
            // Keep the hook free to retire the transports even if cleanup never returns.
            long deadline = System.nanoTime() + CLEANUP_TIMEOUT.toNanos();
            Thread worker = Thread.ofPlatform().name("nge-jvm-cleanup").daemon().start(() -> {
                for (Runnable callback : callbacks) {
                    if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) return;
                    try {
                        callback.run();
                    } catch (RuntimeException | Error failure) {
                        logger.log(Level.SEVERE, "Pre-shutdown cleanup failed", failure);
                    }
                }
            });
            try {
                if (!worker.join(CLEANUP_TIMEOUT)) {
                    worker.interrupt();
                    logger.warning("Pre-shutdown cleanup exceeded its three-second budget");
                }
            } catch (InterruptedException interrupted) {
                worker.interrupt();
                Thread.currentThread().interrupt();
            }
        } finally {
            try {
                shutdownWebsocketHttpClient();
            } finally {
                try {
                    shutdownWorkerPools();
                } finally {
                    executor.shutdownNow();
                }
            }
        }
    }

    // One client per platform, independent of individual transport executors.
    // HTTP fetch clients retain their existing configuration and ownership.
    private HttpClient websocketHttpClient;

    synchronized HttpClient getWebsocketHttpClient() {
        if (websocketHttpClient == null) {
            websocketHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(executor)
                .build();
        }
        return websocketHttpClient;
    }

    private synchronized void shutdownWebsocketHttpClient() {
        if (websocketHttpClient != null) {
            websocketHttpClient.shutdownNow();
        }
    }

    {
        Thread shutdownHook = new Thread(this::shutdown, "nge-jvm-async-shutdown-hook");
        shutdownHook.setDaemon(true);
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    protected class VtExecutor implements AsyncExecutor {

        protected final ExecutorService executor;

        public VtExecutor(ExecutorService executor) {
            this.executor = executor;
        }

        @Override
        public <T> AsyncTask<T> run(Callable<T> r) {
            return wrapPromise((res, rej) -> {
                executor.submit(() -> {
                    try {
                        res.accept(r.call());
                    } catch (Exception e) {
                        rej.accept(e);
                    }
                });
            });
        }

        @Override
        public <T> AsyncTask<T> runLater(Callable<T> r, long delay, TimeUnit unit) {
            long delayMs = unit.toMillis(delay);
            if (delayMs == 0) {
                return run(r);
            }
            return wrapPromise((res, rej) -> {
                executor.submit(() -> {
                    try {
                        Thread.sleep(delayMs);
                        res.accept(r.call());
                    } catch (Exception e) {
                        rej.accept(e);
                    }
                });
            });
        }

        @Override
        public void close() {}
    }

    @Override
    public Executor getExecutor(Object hint, boolean compute, int minThreads, int maxThreads) {
        if (!compute && minThreads == -1 && maxThreads == -1) {
            return namedExecutor(hint, executor::execute);
        }
        return namedExecutor(hint, workerPool(compute, minThreads, maxThreads));
    }

    @Override
    public AsyncExecutor newAsyncExecutor(Object hint) {
        return new VtExecutor(executor);
    }

    @Override
    public long getTimestampSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    @Override
    public <T> Queue<T> newConcurrentQueue(Class<T> claz) {
        return new ConcurrentLinkedQueue<T>();
    }

    @Override
    public AsyncTask<String> schnorrSignAsync(String data, byte privKey[]) {
        return wrapPromise((res, rej) -> {
            CompletableFuture.runAsync(() -> {
                try {
                    String sig = schnorrSign(data, privKey);
                    res.accept(sig);
                } catch (Exception e) {
                    rej.accept(e);
                }
            });
        });
    }

    @Override
    public AsyncTask<Boolean> schnorrVerifyAsync(String data, String sign, byte pubKey[]) {
        return wrapPromise((res, rej) -> {
            CompletableFuture.runAsync(() -> {
                try {
                    boolean verified = schnorrVerify(data, sign, pubKey);
                    res.accept(verified);
                } catch (Exception e) {
                    rej.accept(e);
                }
            });
        });
    }

    @Override
    public AsyncTask<NGEHttpResponseStream> httpRequestStream(
        String method,
        String inurl,
        byte[] body,
        Duration itimeout,
        Map<String, String> headers
    ) {
        if (body != null && !getMemoryLimits().checkForData(body.length)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        URI url = JVMNetworkSecurity.safeHttpUri(inurl);
        Duration timeout = itimeout != null ? itimeout : Duration.ofSeconds(5);

        HttpClient.Builder b = HttpClient
            .newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(executor);
        if (Boolean.getBoolean("nge-platforms.forceHttp1")) {
            b.version(HttpClient.Version.HTTP_1_1);
        }

        HttpClient httpClient = b.build();
        return wrapPromise((res, rej) -> {
            try {
                HttpRequest.Builder requestBuilder = HttpRequest
                    .newBuilder()
                    .uri(url)
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:123.0) Gecko/20100101 Firefox/123.0 nostr4j/1.0"
                    );
                requestBuilder.method(
                    method.toUpperCase(),
                    body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)
                );

                applyHeaders(headers, requestBuilder);
                requestBuilder.timeout(timeout);

                HttpRequest request = requestBuilder.build();
                sendWithValidatedRedirects(httpClient, request, HttpResponse.BodyHandlers.ofInputStream(), 0)
                    .handleAsync(
                        (response, e) -> {
                            if (e != null) {
                                rej.accept(e);
                                return null;
                            }
                            int statusCode = response.statusCode();

                            try {
                                NGEHttpResponseStream streamResponse = new NGEHttpResponseStream(
                                    statusCode,
                                    response.headers().map(),
                                    response.body(),
                                    statusCode >= 200 && statusCode < 300
                                );
                                res.accept(streamResponse);
                            } catch (Exception ex) {
                                logger.log(Level.WARNING, "Error creating stream response", ex);
                                rej.accept(ex);
                            }

                            return null;
                        },
                        executor
                    );
            } catch (Exception e) {
                rej.accept(e);
            }
        });
    }

    @Override
    public AsyncTask<NGEHttpResponse> httpRequest(
        String method,
        String inurl,
        byte[] body,
        Duration itimeout,
        Map<String, String> headers
    ) {
        if (body != null && !getMemoryLimits().checkForData(body.length)) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        HttpRequest.BodyPublisher bodyPublisher = body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(body);
        return httpRequestWithPublisher(method, inurl, bodyPublisher, itimeout, headers);
    }

    @Override
    public AsyncTask<NGEHttpResponse> httpRequest(
        String method,
        String inurl,
        ByteBuffer body,
        Duration itimeout,
        Map<String, String> headers
    ) {
        if (body != null && !getMemoryLimits().checkForData(body.remaining())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        HttpRequest.BodyPublisher bodyPublisher = body == null
            ? HttpRequest.BodyPublishers.noBody()
            : byteBufferBodyPublisher(body);
        return httpRequestWithPublisher(method, inurl, bodyPublisher, itimeout, headers);
    }

    private AsyncTask<NGEHttpResponse> httpRequestWithPublisher(
        String method,
        String inurl,
        HttpRequest.BodyPublisher bodyPublisher,
        Duration itimeout,
        Map<String, String> headers
    ) {
        URI url = JVMNetworkSecurity.safeHttpUri(inurl);
        Duration timeout = itimeout != null ? itimeout : Duration.ofSeconds(5);

        HttpClient.Builder b = HttpClient
            .newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(executor);
        if (Boolean.getBoolean("nge-platforms.forceHttp1")) {
            b.version(HttpClient.Version.HTTP_1_1);
        }

        HttpClient httpClient = b.build();
        return wrapPromise((res, rej) -> {
            try {
                HttpRequest.Builder requestBuilder = HttpRequest
                    .newBuilder()
                    .uri(url)
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:123.0) Gecko/20100101 Firefox/123.0 nostr4j/1.0"
                    );
                requestBuilder.method(method.toUpperCase(), bodyPublisher);

                applyHeaders(headers, requestBuilder);

                requestBuilder.timeout(timeout);

                HttpRequest request = requestBuilder.build();
                sendWithValidatedRedirects(httpClient, request, limitedByteArrayBodyHandler(), 0)
                    .handleAsync(
                        (response, e) -> {
                            if (e != null) {
                                rej.accept(e);
                                return null;
                            }
                            int statusCode = response.statusCode();

                            byte data[] = null;
                            try {
                                data = response.body();
                                if (data != null && !getMemoryLimits().checkForData(data.length)) {
                                    rej.accept(new IllegalArgumentException("Response body exceeds buffer limits"));
                                    return null;
                                }
                            } catch (Exception ex) {
                                logger.log(Level.WARNING, "Error reading response body", ex);
                            }

                            if (statusCode >= 200 && statusCode < 300) {
                                res.accept(new NGEHttpResponse(statusCode, response.headers().map(), data, true));
                            } else {
                                res.accept(new NGEHttpResponse(statusCode, response.headers().map(), data, false));
                            }
                            return null;
                        },
                        executor
                    );
            } catch (Exception e) {
                rej.accept(e);
            }
        });
    }

    private static HttpRequest.BodyPublisher byteBufferBodyPublisher(ByteBuffer body) {
        ByteBuffer template = body.duplicate();
        long contentLength = template.remaining();
        return HttpRequest.BodyPublishers.fromPublisher(
            subscriber ->
                subscriber.onSubscribe(
                    new Flow.Subscription() {
                        private boolean completed;

                        @Override
                        public synchronized void request(long count) {
                            if (completed) {
                                return;
                            }
                            if (count <= 0) {
                                completed = true;
                                subscriber.onError(new IllegalArgumentException("non-positive subscription request"));
                                return;
                            }
                            completed = true;
                            subscriber.onNext(template.asReadOnlyBuffer());
                            subscriber.onComplete();
                        }

                        @Override
                        public synchronized void cancel() {
                            completed = true;
                        }
                    }
                ),
            contentLength
        );
    }

    private HttpResponse.BodyHandler<byte[]> limitedByteArrayBodyHandler() {
        return responseInfo -> {
            responseInfo
                .headers()
                .firstValueAsLong("content-length")
                .ifPresent(length -> {
                    if (!getMemoryLimits().checkForData(length)) {
                        throw new IllegalArgumentException("Response body exceeds buffer limits");
                    }
                });
            return new LimitingBodySubscriber(HttpResponse.BodySubscribers.ofByteArray());
        };
    }

    private class LimitingBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final HttpResponse.BodySubscriber<byte[]> downstream;
        private Flow.Subscription subscription;
        private long received;
        private boolean failed;

        private LimitingBodySubscriber(HttpResponse.BodySubscriber<byte[]> downstream) {
            this.downstream = downstream;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return downstream.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            downstream.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            if (failed) {
                return;
            }
            long chunkSize = 0L;
            for (ByteBuffer buffer : item) {
                chunkSize += buffer.remaining();
            }
            received += chunkSize;
            if (!getMemoryLimits().checkForData(received)) {
                failed = true;
                if (subscription != null) {
                    subscription.cancel();
                }
                downstream.onError(new IllegalArgumentException("Response body exceeds buffer limits"));
                return;
            }
            downstream.onNext(item);
        }

        @Override
        public void onError(Throwable throwable) {
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            downstream.onComplete();
        }
    }

    private <T> CompletableFuture<HttpResponse<T>> sendWithValidatedRedirects(
        HttpClient httpClient,
        HttpRequest request,
        HttpResponse.BodyHandler<T> bodyHandler,
        int redirectCount
    ) {
        return httpClient
            .sendAsync(request, bodyHandler)
            .thenCompose(response -> {
                try {
                    Optional<HttpRequest> redirectRequest = buildValidatedRedirectRequest(
                        request,
                        response,
                        null,
                        null,
                        null,
                        redirectCount
                    );
                    if (redirectRequest.isEmpty()) {
                        return CompletableFuture.completedFuture(response);
                    }
                    closeRedirectResponseBody(response);
                    return sendWithValidatedRedirects(httpClient, redirectRequest.get(), bodyHandler, redirectCount + 1);
                } catch (Throwable t) {
                    closeRedirectResponseBody(response);
                    CompletableFuture<HttpResponse<T>> failed = new CompletableFuture<>();
                    failed.completeExceptionally(t);
                    return failed;
                }
            });
    }

    private Optional<HttpRequest> buildValidatedRedirectRequest(
        HttpRequest request,
        HttpResponse<?> response,
        byte[] originalBody,
        Map<String, String> headers,
        Duration timeout,
        int redirects
    ) {
        if (!NGEUtils.isHttpRedirectStatus(response.statusCode())) {
            return Optional.empty();
        }

        if (redirects >= MAX_HTTP_REDIRECTS) {
            throw new IllegalArgumentException("Too many HTTP redirects");
        }

        Optional<String> location = response.headers().firstValue("location");
        if (location.isEmpty() || location.get().isEmpty()) {
            return Optional.empty();
        }

        URI redirectUri = JVMNetworkSecurity.safeRedirectUri(request.uri(), location.get());
        return Optional.of(buildRedirectRequest(request, redirectUri, response.statusCode()));
    }

    private <T> void closeRedirectResponseBody(HttpResponse<T> response) {
        Object responseBody = response.body();
        if (responseBody instanceof InputStream) {
            try {
                ((InputStream) responseBody).close();
            } catch (IOException e) {
                logger.log(Level.FINEST, "Error closing redirect response body", e);
            }
        }
    }

    private HttpRequest buildRedirectRequest(HttpRequest originalRequest, URI redirectUri, int statusCode) {
        HttpRequest.Builder redirectBuilder = HttpRequest.newBuilder().uri(redirectUri);
        originalRequest.timeout().ifPresent(redirectBuilder::timeout);
        if (NGEUtils.isSameHttpOrigin(originalRequest.uri(), redirectUri)) {
            originalRequest.headers().map().forEach((name, values) -> values.forEach(value -> redirectBuilder.header(name, value)));
        }

        String method = originalRequest.method();
        String redirectMethod = NGEUtils.getHttpMethodForRedirect(method, statusCode);
        // A 303 is a new retrieval, even if the original method was already GET.
        if (!redirectMethod.equals(method) || (statusCode == 303 && "GET".equals(redirectMethod))) {
            redirectBuilder.GET();
        } else {
            redirectBuilder.method(redirectMethod, originalRequest.bodyPublisher().orElse(HttpRequest.BodyPublishers.noBody()));
        }
        return redirectBuilder.build();
    }

    private final List<String> protectedHttpHeaders = List.of("content-length", "host", "transfer-encoding", "connection");

    private void applyHeaders(Map<String, String> headers, HttpRequest.Builder requestBuilder) {
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (!getMemoryLimits().checkForString(entry.getKey().length())) throw new IllegalArgumentException(
                    "Input exceeds buffer limits"
                );
                if (!getMemoryLimits().checkForString(entry.getValue().length())) throw new IllegalArgumentException(
                    "Input exceeds buffer limits"
                );

                String key = entry.getKey().toLowerCase();
                if (protectedHttpHeaders.contains(key)) {
                    logger.log(Level.FINEST, "Skipping protected HTTP header: " + key);
                    continue;
                }
                requestBuilder.header(entry.getKey(), entry.getValue());
            }
        }
    }

    @Override
    public RTCTransport newRTCTransport(Duration p2pAttemptTimeout, String connId, Collection<String> stunServers) {
        if (connId != null && !getMemoryLimits().checkForString(connId.length())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        JVMRTCTransport transport = new JVMRTCTransport();
        try {
            transport.start(p2pAttemptTimeout, newAsyncExecutor(RTCTransport.class), connId, stunServers);
            transport.registerShutdown(this);
            return transport;
        } catch (RuntimeException | Error failure) {
            try {
                transport.close();
            } catch (RuntimeException | Error cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private boolean setSdlClipboard(String text) {
        try {
            Class<?> sdlClipboardClass = Class.forName("org.lwjgl.sdl.SDLClipboard");
            java.lang.reflect.Method sdlSetClipboardText = sdlClipboardClass.getMethod(
                "SDL_SetClipboardText",
                CharSequence.class
            );
            Boolean result = (Boolean) sdlSetClipboardText.invoke(null, text);
            if (Boolean.TRUE.equals(result)) {
                logger.log(Level.FINE, "Set clipboard content via SDL");
                return true;
            }
        } catch (ClassNotFoundException e) {
            logger.log(Level.FINE, "SDL clipboard is not available", e);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to set SDL clipboard content", e);
        }
        return false;
    }

    private String getSdlClipboard() {
        try {
            Class<?> sdlClipboardClass = Class.forName("org.lwjgl.sdl.SDLClipboard");
            java.lang.reflect.Method sdlGetClipboardText = sdlClipboardClass.getMethod("SDL_GetClipboardText");
            String result = (String) sdlGetClipboardText.invoke(null);
            logger.log(Level.FINE, "Retrieved clipboard content via SDL");
            return result != null ? result : "";
        } catch (ClassNotFoundException e) {
            logger.log(Level.FINE, "SDL clipboard is not available", e);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to get SDL clipboard content", e);
        }
        return null;
    }

    private boolean isSdlClipboardAvailable() {
        try {
            Class.forName("org.lwjgl.sdl.SDLClipboard");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private boolean setGlfwClipboard(String text) {
        try {
            Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
            java.lang.reflect.Method glfwSetClipboardString = glfwClass.getMethod(
                "glfwSetClipboardString",
                long.class,
                CharSequence.class
            );
            java.lang.reflect.Method glfwGetCurrentContext = glfwClass.getMethod("glfwGetCurrentContext");

            long window = (Long) glfwGetCurrentContext.invoke(null);
            if (window != 0L) {
                glfwSetClipboardString.invoke(null, window, text);
                logger.log(Level.FINE, "Set clipboard content via GLFW");
                return true;
            }
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to set GLFW clipboard content", e);
        }
        return false;
    }

    private String getGlfwClipboard() {
        try {
            Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
            java.lang.reflect.Method glfwGetClipboardString = glfwClass.getMethod("glfwGetClipboardString", long.class);
            java.lang.reflect.Method glfwGetCurrentContext = glfwClass.getMethod("glfwGetCurrentContext");

            long window = (Long) glfwGetCurrentContext.invoke(null);
            if (window != 0L) {
                String result = (String) glfwGetClipboardString.invoke(null, window);
                logger.log(Level.FINE, "Retrieved clipboard content via GLFW");
                return result != null ? result : "";
            }
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to get GLFW clipboard content", e);
        }
        return null;
    }

    private boolean isGlfwAvailable() {
        try {
            Class.forName("org.lwjgl.glfw.GLFW");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private boolean setAWTClipboard(String data) {
        try {
            Class<?> toolkitClass = Class.forName("java.awt.Toolkit");
            Class<?> clipboardClass = Class.forName("java.awt.datatransfer.Clipboard");
            Class<?> transferableClass = Class.forName("java.awt.datatransfer.Transferable");
            Class<?> stringSelectionClass = Class.forName("java.awt.datatransfer.StringSelection");
            Object toolkit = toolkitClass.getMethod("getDefaultToolkit").invoke(null);
            Object clipboard = toolkitClass.getMethod("getSystemClipboard").invoke(toolkit);
            Object contents = stringSelectionClass.getConstructor(String.class).newInstance(data);
            clipboardClass
                .getMethod("setContents", transferableClass, Class.forName("java.awt.datatransfer.ClipboardOwner"))
                .invoke(clipboard, contents, null);
            return true;
        } catch (Exception e) {
            logger.log(Level.FINE, "Could not set clipboard content (AWT not available)", e);
        }
        return false;
    }

    private String getAWTClipboard() {
        try {
            Class<?> toolkitClass = Class.forName("java.awt.Toolkit");
            Class<?> clipboardClass = Class.forName("java.awt.datatransfer.Clipboard");
            Class<?> dataFlavorClass = Class.forName("java.awt.datatransfer.DataFlavor");
            Object toolkit = toolkitClass.getMethod("getDefaultToolkit").invoke(null);
            Object clipboard = toolkitClass.getMethod("getSystemClipboard").invoke(toolkit);
            Object stringFlavor = dataFlavorClass.getField("stringFlavor").get(null);
            Boolean isAvailable = (Boolean) clipboardClass
                .getMethod("isDataFlavorAvailable", dataFlavorClass)
                .invoke(clipboard, stringFlavor);
            if (isAvailable) {
                Object data = clipboardClass.getMethod("getData", dataFlavorClass).invoke(clipboard, stringFlavor);
                return data.toString();
            }
        } catch (Exception e) {
            logger.log(Level.FINE, "Could not get clipboard content (AWT not available)", e);
        }
        return null;
    }

    private boolean isAWTAvailable() {
        try {
            Class.forName("java.awt.Toolkit");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    @Override
    public void setClipboardContent(String data) {
        if (data == null) data = "";
        if (!getMemoryLimits().checkForString(data.length())) throw new IllegalArgumentException("Input exceeds buffer limits");
        try {
            if (isSdlClipboardAvailable() && setSdlClipboard(data)) {
                return;
            }
            if (isGlfwAvailable() && setGlfwClipboard(data)) {
                return;
            }
            if (isAWTAvailable()) {
                setAWTClipboard(data);
            }
        } catch (Exception e) {
            logger.log(Level.FINE, "Could not set clipboard content", e);
        }
    }

    @Override
    public AsyncTask<String> getClipboardContent() {
        return wrapPromise((res, rej) -> {
            String content = null;
            try {
                if (content == null && isSdlClipboardAvailable()) {
                    content = getSdlClipboard();
                }
                if (content == null && isGlfwAvailable()) {
                    content = getGlfwClipboard();
                }
                if (content == null && isAWTAvailable()) {
                    content = getAWTClipboard();
                }
            } catch (Exception e) {
                logger.log(Level.FINE, "Could not get clipboard content", e);
            }
            content = content != null ? content : "";
            if (!getMemoryLimits().checkForString(content.length())) {
                rej.accept(new IllegalArgumentException("Clipboard content exceeds buffer limits"));
                return;
            }
            res.accept(content);
        });
    }

    @Override
    public void openInWebBrowser(String url) {
        if (!isValidBrowserUrl(url)) {
            logger.log(Level.WARNING, "Invalid or unsafe URL: " + url);
            return;
        }

        BrowserInterceptor interceptor = NGEPlatform.getBrowserInterceptor();
        if (interceptor != null) {
            interceptor.openLink(url);
        } else {
            try {
                Class<?> desktopClass = Class.forName("java.awt.Desktop");
                Boolean isSupported = (Boolean) desktopClass.getMethod("isDesktopSupported").invoke(null);
                if (isSupported) {
                    Object desktop = desktopClass.getMethod("getDesktop").invoke(null);
                    Boolean browseSupported = (Boolean) desktopClass
                        .getMethod("isSupported", Class.forName("java.awt.Desktop$Action"))
                        .invoke(desktop, Enum.valueOf((Class<Enum>) Class.forName("java.awt.Desktop$Action"), "BROWSE"));
                    if (browseSupported) {
                        URI uri = new URI(url);
                        desktopClass.getMethod("browse", URI.class).invoke(desktop, uri);
                        return;
                    }
                }
                String os = System.getProperty("os.name").toLowerCase();
                if (os.contains("win")) {
                    Runtime.getRuntime().exec(new String[] { "rundll32", "url.dll,FileProtocolHandler", url });
                } else if (os.contains("mac")) {
                    Runtime.getRuntime().exec(new String[] { "open", url });
                } else if (os.contains("nix") || os.contains("nux")) {
                    String[] browsers = { "xdg-open", "google-chrome", "firefox", "mozilla", "opera" };
                    for (String browser : browsers) {
                        try {
                            Runtime.getRuntime().exec(new String[] { browser, url });
                            return;
                        } catch (Exception e) {}
                    }
                }
            } catch (Exception e) {
                logger.log(Level.WARNING, "Failed to open URL in browser", e);
            }
        }
    }

    private boolean isValidBrowserUrl(String url) {
        try {
            // Check for null or empty URLs
            if (url == null || url.isEmpty()) {
                return false;
            }

            // Check url too long
            if (url.length() > 4096) {
                return false;
            }

            // Check for non-printable characters
            for (int i = 0; i < url.length(); i++) {
                char c = url.charAt(i);
                if (c <= 0x1F || c == 0x7F) {
                    return false;
                }
            }

            URI uri = new URI(url);
            String scheme = uri.getScheme();

            // Check invalid scheme
            if (
                scheme == null ||
                !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("mailto"))
            ) {
                return false;
            }

            // Check invalid host
            if (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) {
                if (uri.getHost() == null || uri.getHost().isEmpty()) {
                    return false;
                }
            }

            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public byte[] scrypt(byte[] P, byte[] S, int N, int r, int p2, int dkLen) {
        if (!getMemoryLimits().checkForData(P.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(S.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(dkLen)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(N)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(r)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(p2)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData((long) r * p2)) throw new IllegalArgumentException("Input exceeds buffer limits");

        try {
            if (dkLen <= 0) {
                throw new IllegalArgumentException("dkLen must be > 0");
            }

            if (N <= 0 || (N & (N - 1)) != 0) {
                throw new IllegalArgumentException("N must be > 0 and a power of 2");
            }

            if (r <= 0) {
                throw new IllegalArgumentException("r must be > 0");
            }

            if (p2 <= 0) {
                throw new IllegalArgumentException("p must be > 0");
            }

            return SCrypt.generate(P, S, N, r, p2, dkLen);
        } catch (Exception e) {
            throw new SecurityException("SCrypt operation failed", e);
        }
    }

    @Override
    public String nfkc(String str) {
        if (!getMemoryLimits().checkForString(str.length())) throw new IllegalArgumentException("Input exceeds buffer limits");

        String normalized = Normalizer.normalize(str, Normalizer.Form.NFKC);
        return normalized;
    }

    @Override
    public VStore getDataStore(String appName, String storeName) {
        if (!getMemoryLimits().checkForString(appName.length())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!getMemoryLimits().checkForString(storeName.length())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        appName = NGEUtils.censorSpecial(appName);
        storeName = NGEUtils.censorSpecial(storeName);
        logger.finer("Data store path: " + Util.getSystemDataPath(appName).resolve(storeName));
        return new VStore(new FileSystemVStore(Util.getSystemDataPath(appName).resolve(storeName)));
    }

    @Override
    public VStore getCacheStore(String appName, String cacheName) {
        if (!getMemoryLimits().checkForString(appName.length())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );
        if (!getMemoryLimits().checkForString(cacheName.length())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        appName = NGEUtils.censorSpecial(appName);
        cacheName = NGEUtils.censorSpecial(cacheName);
        logger.finer("Cache store path: " + Util.getSystemCachePath(appName).resolve(cacheName));
        return new VStore(new FileSystemVStore(Util.getSystemCachePath(appName).resolve(cacheName)));
    }

    protected final Cleaner cleaner = Cleaner.create();

    @Override
    public Runnable registerFinalizer(Object obj, Runnable finalizer) {
        Cleanable cls = cleaner.register(obj, finalizer);
        return () -> {
            if (cls != null) {
                cls.clean();
            }
        };
    }

    @Override
    public boolean isLoopbackAddress(URI uri) {
        try {
            // 1. Loopback, private, and any-local addresses
            InetAddress address = InetAddress.getByName(uri.getHost());
            if (
                address.isLoopbackAddress() ||
                address.isAnyLocalAddress() ||
                address.isLinkLocalAddress() ||
                address.isSiteLocalAddress() ||
                isPrivateAddress(address)
            ) return true;

            // 2. any ip of the local machine
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress localAddr = addrs.nextElement();
                    if (address.equals(localAddr)) {
                        return true;
                    }
                }
            }

            return false;
        } catch (Exception e) {
            logger.log(Level.WARNING, "Error checking loopback address", e);
            return super.isLoopbackAddress(uri);
        }
    }

    private boolean isPrivateAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            return (
                first == 10 ||
                (first == 172 && second >= 16 && second <= 31) ||
                (first == 192 && second == 168) ||
                (first == 100 && second >= 64 && second <= 127)
            );
        }
        return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }

    @Override
    public InputStream openResource(String resourceName) throws IOException {
        if (!getMemoryLimits().checkForString(resourceName.length())) throw new IllegalArgumentException(
            "Input exceeds buffer limits"
        );

        String fullpath = resourceName;
        if (fullpath.startsWith("/")) {
            fullpath = fullpath.substring(1);
        }
        InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream(fullpath);
        if (is == null) {
            is = JVMAsyncPlatform.class.getClassLoader().getResourceAsStream(fullpath);
        }

        if (is == null) {
            throw new IOException("Resource not found: " + resourceName);
        }
        return is;
    }

    @Override
    public byte[] aes256cbc(byte[] key, byte[] iv, byte[] data, boolean forEncryption) {
        if (!getMemoryLimits().checkForData(key.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(iv.length)) throw new IllegalArgumentException("Input exceeds buffer limits");
        if (!getMemoryLimits().checkForData(data.length)) throw new IllegalArgumentException("Input exceeds buffer limits");

        try {
            BufferedBlockCipher cipher = new PaddedBufferedBlockCipher(
                CBCBlockCipher.newInstance(AESEngine.newInstance()),
                new PKCS7Padding()
            );

            KeyParameter keyParam = new KeyParameter(key);
            ParametersWithIV parameters = new ParametersWithIV(keyParam, iv);

            cipher.init(forEncryption, parameters);

            byte[] output = new byte[cipher.getOutputSize(data.length)];
            int length = cipher.processBytes(data, 0, data.length, output, 0);
            length += cipher.doFinal(output, length);

            if (length < output.length) {
                byte[] result = new byte[length];
                System.arraycopy(output, 0, result, 0, length);
                return result;
            }

            return output;
        } catch (Exception e) {
            throw new RuntimeException("AES-256-CBC operation failed", e);
        }
    }

    @Override
    public String getPlatformName() {
        return "JVM";
    }

    public void panic(String err) {
        panicImpl(err);
    }

    private static void panicImpl(String err) {
        System.err.println(err);
        System.exit(1);
        throw new RuntimeException("PANIC: " + err);
    }
}
