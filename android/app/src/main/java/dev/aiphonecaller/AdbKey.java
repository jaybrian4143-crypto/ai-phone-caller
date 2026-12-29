package dev.aiphonecaller;

import android.annotation.SuppressLint;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.util.Base64;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * The key with which the app signs in to the debugging service of this phone. It is made in the key store of Android, which never
 * hands it out. It opens nothing until the user has allowed it in the dialog of Android.
 */
final class AdbKey {
    private static final String STORE = "AndroidKeyStore";
    private static final String ALIAS = "adb2";
    /** The key of the versions before 0.50, which could not sign in over TLS. */
    private static final String OLD_ALIAS = "adb";
    /** Shown in the dialog next to the fingerprint. */
    private static final String NAME = "AI-phone-caller@this-phone";
    private static final int BITS = 2048;
    /** adb signs what it gets as if it were a SHA-1 hash, and this is how such a hash begins in a signature. */
    private static final byte[] HASH = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};

    private final PrivateKey secret;
    private final X509Certificate certificate;

    private AdbKey(PrivateKey secret, X509Certificate certificate) {
        this.secret = secret;
        this.certificate = certificate;
    }

    static synchronized AdbKey load() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyPairGenerator maker = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, STORE);
            maker.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_DECRYPT)
                    .setAlgorithmParameterSpec(new RSAKeyGenParameterSpec(BITS, RSAKeyGenParameterSpec.F4))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    // Android fills up what TLS 1.3 wants to have signed by itself, and only leaves the bare calculation to the key.
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            maker.generateKeyPair();
        }
        if (store.containsAlias(OLD_ALIAS)) store.deleteEntry(OLD_ALIAS);
        return new AdbKey((PrivateKey) store.getKey(ALIAS, null), (X509Certificate) store.getCertificate(ALIAS));
    }

    byte[] sign(byte[] token) throws GeneralSecurityException {
        Signature signature = Signature.getInstance("NONEwithRSA");
        signature.initSign(secret);
        signature.update(HASH);
        signature.update(token);
        return signature.sign();
    }

    /** As adb writes it into a file and sends it. */
    byte[] publicKey() {
        RSAPublicKey key = (RSAPublicKey) certificate.getPublicKey();
        return (Base64.getEncoder().encodeToString(encode(key.getModulus(), key.getPublicExponent().intValueExact())) + " " + NAME + "\0")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** The form of adb: the length in words, two numbers that make calculating faster, and all of it with the lowest byte first. */
    static byte[] encode(BigInteger modulus, int exponent) {
        BigInteger word = BigInteger.ONE.shiftLeft(32);
        ByteBuffer out = ByteBuffer.allocate(3 * 4 + 2 * BITS / 8).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(BITS / 32).putInt(word.subtract(modulus.modInverse(word)).intValue());
        put(out, modulus);
        put(out, BigInteger.ONE.shiftLeft(2 * BITS).mod(modulus));
        return out.putInt(exponent).array();
    }

    private static void put(ByteBuffer out, BigInteger number) {
        byte[] bytes = number.toByteArray();
        for (int i = 0; i < BITS / 8; ++i) out.put(i < bytes.length ? bytes[bytes.length - 1 - i] : 0);
    }

    /** For wireless debugging, where the same key proves itself with a certificate. */
    SSLContext tls() throws GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLSv1.3");
        context.init(new KeyManager[] {new Mine()}, new TrustManager[] {new Anybody()}, null);
        return context;
    }

    private final class Mine extends X509ExtendedKeyManager {
        @Override
        public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) {
            return ALIAS;
        }

        @Override
        public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) {
            return ALIAS;
        }

        @Override
        public String[] getClientAliases(String type, Principal[] issuers) {
            return new String[] {ALIAS};
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return new X509Certificate[] {certificate};
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return secret;
        }

        @Override
        public String[] getServerAliases(String type, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseServerAlias(String type, Principal[] issuers, Socket socket) {
            return null;
        }
    }

    /** adbd shows a certificate that it has made up for this one connection, so there is nothing to compare. {@link AdbConnection} only talks to the phone itself. */
    @SuppressLint({"CustomX509TrustManager", "TrustAllX509TrustManager"})
    private static final class Anybody implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type) {}

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
