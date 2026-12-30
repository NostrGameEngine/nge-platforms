package org.ngengine.platform.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.File;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collection;
import java.util.HashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;
import org.ngengine.platform.SafeFlag;
import org.ngengine.platform.VStore;
import org.ngengine.platform.json.JavaScriptJSON;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import javax.crypto.Mac;
import javax.crypto.NoSuchPaddingException;
import org.bouncycastle.crypto.engines.ChaCha7539Engine;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.BufferedBlockCipher;
import org.bouncycastle.crypto.CipherParameters;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.engines.AESEngine;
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
import org.ngengine.platform.FailedToSignException;
import org.ngengine.platform.secp256k1.Secp256k1RecoverableSignature;
import org.ngengine.platform.ThrowableFunction;
import org.ngengine.platform.transport.NGEHttpResponse;
import org.ngengine.platform.transport.NGEHttpResponseStream;
import org.ngengine.platform.transport.RTCTransport;
import org.ngengine.platform.transport.WebsocketTransport;
import org.ngengine.platform.NGEAllocator;

public class AndroidThreadedPlatform extends NGEPlatform {

    static {
        Provider provider = Security.getProvider("BC");
        if (!(provider instanceof org.bouncycastle.jce.provider.BouncyCastleProvider)) {
            Security.removeProvider("BC");
            Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        }
        System.out.println("Using BouncyCastle provider: " +
                Security.getProvider("BC"));
        
    }

    /**
     * Created on first use so AOT compilation cannot snapshot an RNG instance
     * (and its seed/state) into compiled application state.
     */
    private static final class SecureRandomHolder {

        private static final SecureRandom INSTANCE = newSecureRandom();
    }
    private static final byte EMPTY32[] = new byte[32];
    private static final byte EMPTY0[] = new byte[0];
    private static final BigInteger ONE = BigInteger.ONE;

    
    private Context androidContext;
    private static final Logger logger = Logger.getLogger(AndroidThreadedPlatform.class.getName());
    private final AsyncExecutor httpExecutor = newAsyncExecutor();
    private final AsyncExecutor rtcExecutor = newAsyncExecutor();
    private final ScheduledExecutorService websocketExecutor = Executors.newScheduledThreadPool(4);
    private static final NGEAllocator allocator = new AndroidNGEAllocator();
    private static final int MAX_HTTP_REDIRECTS = 20;

    @Override
    public NGEAllocator getNativeAllocator() {
        return allocator;
    }
    
    public static SecureRandom newSecureRandom() {
        try {
            return SecureRandom.getInstanceStrong();
        } catch (NoSuchAlgorithmException e) {
            panicImpl("No strong secure random available: " + e.getMessage());
            throw new RuntimeException(e); 
        }
    }

    private static SecureRandom getSecureRandom() {
        return SecureRandomHolder.INSTANCE;
    }
    

    public AndroidThreadedPlatform(Context context) {
        super();
        this.androidContext = context;
    }

    @Override
    public void setClipboardContent(String data) {
        ClipboardManager clipboard = (ClipboardManager) androidContext.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            ClipData clip = ClipData.newPlainText("NGE Clipboard Data", data);
            clipboard.setPrimaryClip(clip);
        }
    }

    @Override
    public AsyncTask<String> getClipboardContent() {
        return wrapPromise((res, rej) -> {
            ClipboardManager clipboard = (ClipboardManager) androidContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null && clipboard.hasPrimaryClip()) {
                ClipData clip = clipboard.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence text = clip.getItemAt(0).getText();
                    res.accept( text != null ? text.toString() : "");
                    return ;
                }
            }
            res.accept("");
        });
    }

    @Override
    public void openInWebBrowser(String url) {
        try {
            Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            browserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            androidContext.startActivity(browserIntent);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to open URL in web browser", e);
        }
    }

    @Override
    public VStore getCacheStore(String appName, String storeName) {
        appName = NGEUtils.censorSpecial(appName);
        storeName = NGEUtils.censorSpecial(storeName);
        File cacheDir = new File(androidContext.getCacheDir(), appName);
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
        logger.fine("Cache store path: " + cacheDir.getAbsolutePath());
        return new VStore(new FileSystemVStore(cacheDir.toPath().resolve(storeName)));
    }

    @Override
    public VStore getDataStore(String appName, String storeName) {
        appName = NGEUtils.censorSpecial(appName);
        storeName = NGEUtils.censorSpecial(storeName);
        File dataDir = new File(androidContext.getFilesDir(), appName);
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        logger.fine("Data store path: " + dataDir.getAbsolutePath());
        return new VStore(new FileSystemVStore(dataDir.toPath().resolve(storeName)));
    }

 

    // used for unit tests
    private static final SafeFlag _NO_AUX_RANDOM = new SafeFlag(false);

    ///
    ///

    private static final class PContext {

        MessageDigest sha256;
        Gson json;
        ECParameterSpec secp256k1;

        PContext() throws NoSuchAlgorithmException, NoSuchPaddingException {
            sha256 = MessageDigest.getInstance("SHA-256");
            json = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
            secp256k1 = ECNamedCurveTable.getParameterSpec("secp256k1");
        }
    }

    private static final ThreadLocal<PContext> context = ThreadLocal.withInitial(() -> {
        try {
            return new PContext();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    });

    @Override
    public byte[] randomBytes(int n) {
        SecureRandom random = getSecureRandom();
        synchronized (random) {
            byte[] bytes = new byte[n];
            random.nextBytes(bytes);
            return bytes;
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
        return Schnorr.genPubKey(secKey);
    }

    @Override
    public String sha256(String data) {
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        return NGEUtils.bytesToHex(sha256(bytes));
    }

    @Override
    public byte[] sha256(byte data[]) {
        PContext ctx = context.get();
        MessageDigest digest = ctx.sha256;
        byte[] hash = digest.digest(data);
        return hash;
    }

    @Override
    public ByteBuffer sha256(ByteBuffer data) {
        if (data == null) throw new NullPointerException("data");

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
        PContext ctx = context.get();
        T parsed = ctx.json.fromJson(json, claz);
        Object ordered = JavaScriptJSON.orderedCopy(parsed);
        return claz.isInstance(ordered) ? claz.cast(ordered) : parsed;
    }

    @Override
    public String schnorrSign(String data, byte priv[]) throws FailedToSignException {
        byte dataB[] = NGEUtils.hexToByteArray(data);
        byte sigB[] = Schnorr.sign(dataB, priv, _NO_AUX_RANDOM.get() ? null : randomBytes(32));
        String sig = NGEUtils.bytesToHex(sigB);
        return sig;
    }

    @Override
    public boolean schnorrVerify(String data, String sign, byte pub[]) {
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
        PContext ctx = context.get();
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
        BigInteger d = new BigInteger(1, privateKey);
        BigInteger n = context.get().secp256k1.getN();
        return d.compareTo(ONE) >= 0 && d.compareTo(n) < 0;
    }

    @Override
    public boolean secp256k1PublicKeyVerify(byte[] publicKey) {
        if (publicKey == null || !(publicKey.length == 33 || publicKey.length == 65)) {
            return false;
        }
        try {
            ECPoint point = context.get().secp256k1.getCurve().decodePoint(publicKey).normalize();
            return !point.isInfinity() && point.isValid();
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public byte[] secp256k1PublicKeyCreate(byte[] privateKey, boolean compressed) {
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
        assert NGEUtils.allZeroes(EMPTY32);
        if (salt == null || salt.length == 0)
            salt = EMPTY32;
        return hmac(salt, ikm, null);
    }

    @Override
    public byte[] hkdf_expand(byte[] prk, byte[] info, int length) {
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
        return Base64.getEncoder().encodeToString(data);
    }

    @Override
    public byte[] base64decode(String data) {
        try {
            return Base64.getDecoder().decode(data);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid base64 " + e.getMessage());
        }
    }

    @Override
    public byte[] chacha20(byte[] key, byte[] nonce, byte[] padded, boolean forEncryption) {
        try {
            if (key == null || key.length != 32) {
                throw new IllegalArgumentException("ChaCha20 key must be 32 bytes");
            }
            if (nonce == null || nonce.length != 12) {
                throw new IllegalArgumentException("ChaCha20 nonce must be 12 bytes");
            }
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
    public byte[] xchacha20poly1305(byte[] key, byte[] nonce24, byte[] data, byte[] associatedData,
            boolean forEncryption) {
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
        return new AndroidWebsocketTransport(this, websocketExecutor);
    }

    @Override
    public <T> AsyncTask<T> promisify(BiConsumer<Consumer<T>, Consumer<Throwable>> func, AsyncExecutor executor) {
        CompletableFuture<T> fut = new CompletableFuture<>();
        if (executor != null && executor instanceof TExecutor) {
            try {
                ((TExecutor) executor).executor.submit(() -> {
                    try {
                        func.accept(
                                r -> {
                                    fut.complete(r);
                                },
                                err -> {
                                    fut.completeExceptionally(err);
                                });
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
                        });
            } catch (Throwable e) {
                fut.completeExceptionally(e);
            }
        }
        return new AsyncTask<T>() {
            private volatile boolean cancelled = false;

            private Throwable normalize(Throwable throwable) {
                Throwable current = throwable;
                while (
                        current instanceof CompletionException ||
                        current instanceof ExecutionException
                ) {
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
                            if (executor != null && executor instanceof TExecutor) {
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
                                        ((TExecutor) executor).executor);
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
                        executor);
            }

            @Override
            public <R> AsyncTask<R> compose(ThrowableFunction<T, AsyncTask<R>> func2) {
                return promisify(
                        (res, rej) -> {
                            if (executor != null && executor instanceof TExecutor) {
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
                                        ((TExecutor) executor).executor);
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
                        executor);
            }

            @Override
            public AsyncTask<T> catchException(Consumer<Throwable> func2) {
                // synchronized (fut) {
                if (executor != null && executor instanceof TExecutor) {
                    fut.handleAsync(
                            (result, exception) -> {
                                if (exception != null) {
                                    func2.accept(normalize(exception));
                                }
                                return null;
                            },
                            ((TExecutor) executor).executor);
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
                // Transport cleanup must still complete after its executor stops accepting work.
                fut.whenComplete((result, exception) -> {
                    if (exception == null) {
                        success.accept(result);
                    } else {
                        failure.accept(normalize(exception));
                    }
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


    private class TExecutor implements AsyncExecutor {

        protected final ScheduledExecutorService executor;

        public TExecutor() {
            this.executor = Executors.newScheduledThreadPool(4);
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
            return wrapPromise((res, rej) -> {
                executor.schedule(
                        () -> {
                            try {
                                res.accept(r.call());
                            } catch (Exception e) {
                                rej.accept(e);
                            }
                        },
                        delay,
                        unit);
            });
        }

        @Override
        public void close() {
            executor.shutdown();
        }
    }

    @Override
    public Executor getExecutor(Object hint, boolean compute, int minThreads, int maxThreads) {
        return namedExecutor(hint, workerPool(compute, minThreads, maxThreads));
    }

    @Override
    public AsyncExecutor newAsyncExecutor(Object hint) {
        return new TExecutor();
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

    private String getSafeRedirectUrl(URL requestUrl, HttpURLConnection connection) throws Exception {
        String location = connection.getHeaderField("Location");
        if (location == null || location.isEmpty()) {
            return null;
        }
        URI redirectUri = NGEUtils.safeURI(new URL(requestUrl, location).toURI());
        String scheme = redirectUri.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("Invalid HTTP redirect URI scheme: " + redirectUri.getScheme());
        }
        return redirectUri.toString();
    }

    private HttpURLConnection openHttpConnection(
            String url,
            String method,
            byte[] body,
            int timeoutMs,
            Map<String, String> headers) throws Exception {
        return openHttpConnection(
                url,
                method,
                body == null ? null : ByteBuffer.wrap(body),
                timeoutMs,
                headers);
    }

    private HttpURLConnection openHttpConnection(
            String url,
            String method,
            ByteBuffer body,
            int timeoutMs,
            Map<String, String> headers) throws Exception {
        String currentUrl = url;
        int redirects = 0;
        while (true) {
            URL requestUrl = new URL(currentUrl);
            HttpURLConnection connection = (HttpURLConnection) requestUrl.openConnection();
            boolean handoff = false;
            try {
                connection.setRequestMethod(method.toUpperCase(java.util.Locale.ROOT));
                connection.setConnectTimeout(timeoutMs);
                connection.setReadTimeout(timeoutMs);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:123.0) Gecko/20100101 Firefox/123.0 nostr4j/1.0");
                applyHeaders(headers, connection);
                writeRequestBody(connection, body);

                int statusCode = connection.getResponseCode();
                String redirectUrl = NGEUtils.isHttpRedirectStatus(statusCode) ? getSafeRedirectUrl(requestUrl, connection) : null;
                if (redirectUrl == null) {
                    handoff = true;
                    return connection;
                }
                if (++redirects > MAX_HTTP_REDIRECTS) throw new IOException("Too many HTTP redirects");
                if (!NGEUtils.isSameHttpOrigin(requestUrl.toURI(), URI.create(redirectUrl))) headers = null;
                String redirectMethod = NGEUtils.getHttpMethodForRedirect(method, statusCode);
                if (!redirectMethod.equals(method) || (statusCode == 303 && "GET".equals(redirectMethod))) {
                    body = null;
                }
                method = redirectMethod;
                currentUrl = redirectUrl;
            } finally {
                if (!handoff) connection.disconnect();
            }
        }
    }

    private void writeRequestBody(HttpURLConnection connection, ByteBuffer body) throws IOException {
        if (body == null || !body.hasRemaining()) {
            return;
        }

        connection.setDoOutput(true);
        ByteBuffer source = body.duplicate();
        try (OutputStream os = connection.getOutputStream()) {
            if (source.hasArray()) {
                os.write(source.array(), source.arrayOffset() + source.position(), source.remaining());
            } else {
                byte[] chunk = new byte[Math.min(8192, source.remaining())];
                while (source.hasRemaining()) {
                    int length = Math.min(chunk.length, source.remaining());
                    source.get(chunk, 0, length);
                    os.write(chunk, 0, length);
                }
            }
            os.flush();
        }
    }

    @Override
    public AsyncTask<NGEHttpResponseStream> httpRequestStream(
            String method,
            String inurl,
            byte[] body,
            Duration itimeout,
            Map<String, String> headers) {

        String url = NGEUtils.safeURI(inurl).toString();
        int timeoutMs = (int) (itimeout != null ? itimeout.toMillis() : Duration.ofSeconds(60 * 2).toMillis());

        return wrapPromise((res, rej) -> {
            httpExecutor.run(() -> {
                HttpURLConnection connection = null;
                try {
                    connection = openHttpConnection(url, method, body, timeoutMs, headers);
                    NGEHttpResponseStream response = openStreamResponse(connection);
                    res.accept(response);
                    connection = null;

                } catch (Exception e) {
                    rej.accept(e);
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }
                return null;
            });
        });
    }

    // On success the body owns the connection; on failure ownership stays with the caller.
    static NGEHttpResponseStream openStreamResponse(HttpURLConnection connection) throws IOException {
        int statusCode = connection.getResponseCode();
        Map<String, List<String>> responseHeaders = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
            if (entry.getKey() != null) responseHeaders.put(entry.getKey(), entry.getValue());
        }
        InputStream data = statusCode >= 400 ? connection.getErrorStream() : connection.getInputStream();
        InputStream body;
        if (data == null) {
            connection.disconnect();
            body = new ByteArrayInputStream(new byte[0]);
        } else {
            body = new FilterInputStream(data) {
                private boolean closed;

                @Override
                public synchronized void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    try {
                        super.close();
                    } finally {
                        connection.disconnect();
                    }
                }
            };
        }
        return new NGEHttpResponseStream(statusCode, responseHeaders, body, statusCode >= 200 && statusCode < 300);
    }
    
    @Override
    public AsyncTask<NGEHttpResponse> httpRequest(
            String method,
            String inurl,
            byte[] body,
            Duration itimeout,
            Map<String, String> headers) {
        return httpRequestInternal(
                method,
                inurl,
                body == null ? null : ByteBuffer.wrap(body),
                itimeout,
                headers);
    }

    @Override
    public AsyncTask<NGEHttpResponse> httpRequest(
            String method,
            String inurl,
            ByteBuffer body,
            Duration itimeout,
            Map<String, String> headers) {
        return httpRequestInternal(
                method,
                inurl,
                body == null ? null : body.duplicate(),
                itimeout,
                headers);
    }

    private AsyncTask<NGEHttpResponse> httpRequestInternal(
            String method,
            String inurl,
            ByteBuffer body,
            Duration itimeout,
            Map<String, String> headers) {
        if (body != null && !getMemoryLimits().checkForData(body.remaining())) {
            throw new IllegalArgumentException("Input exceeds buffer limits");
        }
        String url = NGEUtils.safeURI(inurl).toString();
        int timeoutMs = (int) (itimeout != null ? itimeout.toMillis() : Duration.ofSeconds(60 * 2).toMillis());

        return wrapPromise((res, rej) -> {
            httpExecutor.run(() -> {
                HttpURLConnection connection = null;
                try {
                    connection = openHttpConnection(url, method, body, timeoutMs, headers);

                    // Get response
                    int statusCode = connection.getResponseCode();

                    // Read response body
                    byte[] data;
                    try {
                        // Choose input stream based on response code
                        InputStream inputStream = statusCode >= 400
                                ? connection.getErrorStream()
                                : connection.getInputStream();

                        if (inputStream == null) {
                            data = new byte[0];
                        } else {
                            // Read the entire stream
                            ByteArrayOutputStream baos = new ByteArrayOutputStream();
                            byte[] buffer = new byte[4096];
                            int bytesRead;
                            while ((bytesRead = inputStream.read(buffer)) != -1) {
                                baos.write(buffer, 0, bytesRead);
                            }
                            data = baos.toByteArray();
                            inputStream.close();
                        }
                    } catch (Exception ex) {
                        logger.log(Level.WARNING, "Error reading response body", ex);
                        data = new byte[0];
                    }

                    // Get response headers
                    Map<String, List<String>> responseHeaders = new HashMap<>();
                    for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
                        if (entry.getKey() != null) {
                            responseHeaders.put(entry.getKey(), entry.getValue());
                        }
                    }

                    // Create response object based on status code
                    boolean success = statusCode >= 200 && statusCode < 300;
                    NGEHttpResponse response = new NGEHttpResponse(statusCode, responseHeaders, data, success);
                    res.accept(response);

                } catch (Exception e) {
                    rej.accept(e);
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }
                return null;
            });
        });
    }
    
    private final List<String> protectedHttpHeaders = List.of("content-length", "host", "transfer-encoding",
            "connection");

    private void applyHeaders(Map<String, String> headers, HttpURLConnection connection) {
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String key = entry.getKey().toLowerCase();
                if (protectedHttpHeaders.contains(key)) {
                    logger.log(Level.FINEST, "Skipping protected HTTP header: " + key);
                    continue;
                }
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
        }
    }
    
    @Override
    public RTCTransport newRTCTransport(Duration p2pAttemptTimeout, String connId, Collection<String> stunServers) {
        AndroidRTCTransport transport = new AndroidRTCTransport();
        transport.start(p2pAttemptTimeout, rtcExecutor, connId, stunServers);
        return transport;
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
            if (scheme == null ||
                    !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")
                            || scheme.equalsIgnoreCase("mailto"))) {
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
        String normalized = Normalizer.normalize(str, Normalizer.Form.NFKC);
        return normalized;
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
            // 1. Loopback and Any Local
            InetAddress address = InetAddress.getByName(uri.getHost());
            if (address.isLoopbackAddress() || address.isAnyLocalAddress())
                return true;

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

    @Override
    public InputStream openResource(String resourceName) throws IOException {
        String fullpath = resourceName;
        if (fullpath.startsWith("/")) {
            fullpath = fullpath.substring(1);
        }
        InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream(fullpath);
        if (is == null) {
            is = AndroidThreadedPlatform.class.getClassLoader().getResourceAsStream(fullpath);
        }

        if (is == null) {
            throw new IOException("Resource not found: " + resourceName);
        }
        return is;
    }

    @Override
    public byte[] aes256cbc(byte[] key, byte[] iv, byte[] data, boolean forEncryption) {
        try {
            BufferedBlockCipher cipher = new PaddedBufferedBlockCipher(
                    CBCBlockCipher.newInstance(AESEngine.newInstance()),
                    new PKCS7Padding());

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
        return "ART";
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
