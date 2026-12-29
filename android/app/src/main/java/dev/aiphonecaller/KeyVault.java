package dev.aiphonecaller;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Keeps the key of one AI service encrypted on this phone, each in a file of its own. The key that protects it stays inside the Android
 * Keystore, so the saved file is useless elsewhere.
 */
final class KeyVault {
    private static final String KEYSTORE = "AndroidKeyStore";
    static final String CIPHER = "AES/GCM/NoPadding";
    private static final String VALUE = "value";
    private static final String NONCE = "nonce";

    private final SharedPreferences store;
    private final String alias;

    KeyVault(Context context, AiService service) {
        store = context.getSharedPreferences(service.file, Context.MODE_PRIVATE);
        alias = service.alias;
    }

    boolean hasKey() {
        return store.contains(VALUE);
    }

    void save(String apiKey) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.ENCRYPT_MODE, protector(alias));
        byte[] encrypted = cipher.doFinal(apiKey.getBytes(StandardCharsets.UTF_8));
        store.edit().putString(VALUE, Base64.getEncoder().encodeToString(encrypted))
                .putString(NONCE, Base64.getEncoder().encodeToString(cipher.getIV())).apply();
    }

    String load() throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(CIPHER);
        byte[] nonce = Base64.getDecoder().decode(store.getString(NONCE, ""));
        cipher.init(Cipher.DECRYPT_MODE, protector(alias), new GCMParameterSpec(128, nonce));
        return new String(cipher.doFinal(Base64.getDecoder().decode(store.getString(VALUE, ""))), StandardCharsets.UTF_8);
    }

    void delete() {
        store.edit().clear().apply();
    }

    /** The key with this name, made on first use. It never leaves the Android Keystore. */
    static synchronized SecretKey protector(String alias) throws GeneralSecurityException {
        try {
            KeyStore keystore = KeyStore.getInstance(KEYSTORE);
            keystore.load(null);
            Key existing = keystore.getKey(alias, null);
            if (existing != null) return (SecretKey) existing;
        } catch (IOException error) {
            throw new GeneralSecurityException(error);
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
