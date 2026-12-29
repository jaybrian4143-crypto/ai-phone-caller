package dev.aiphonecaller;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

/** A list that is kept encrypted on this phone and stays out of every backup. */
final class SecretFile {
    private static final String KEY = "notes";
    private static final int NONCE_BYTES = 12;

    private static final String ASIDE = "-damaged";

    private final AtomicFile file;

    SecretFile(Context context, String name) {
        file = new AtomicFile(new File(context.getNoBackupFilesDir(), name));
    }

    /** Empty when there is nothing yet. A file that cannot be read is an error and is not overwritten. */
    JSONArray read() throws IOException {
        byte[] plain = readBytes();
        try {
            return plain == null ? new JSONArray() : new JSONArray(new String(plain, StandardCharsets.UTF_8));
        } catch (JSONException error) {
            throw new IOException("unreadable", error);
        }
    }

    /** Null when there is nothing. */
    byte[] readBytes() throws IOException {
        if (!file.getBaseFile().exists()) return null;
        byte[] stored = file.readFully();
        try {
            Cipher cipher = Cipher.getInstance(KeyVault.CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, KeyVault.protector(KEY), new GCMParameterSpec(128, stored, 0, NONCE_BYTES));
            return cipher.doFinal(stored, NONCE_BYTES, stored.length - NONCE_BYTES);
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            throw new IOException("unreadable", error);
        }
    }

    /** Either the whole new list is stored or the old one stays. */
    void write(JSONArray list) throws IOException {
        writeBytes(list.toString().getBytes(StandardCharsets.UTF_8));
    }

    void writeBytes(byte[] plain) throws IOException {
        byte[] stored;
        try {
            Cipher cipher = Cipher.getInstance(KeyVault.CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, KeyVault.protector(KEY));
            byte[] encrypted = cipher.doFinal(plain);
            stored = ByteBuffer.allocate(NONCE_BYTES + encrypted.length).put(cipher.getIV()).put(encrypted).array();
        } catch (GeneralSecurityException error) {
            throw new IOException("not encrypted", error);
        }
        FileOutputStream output = file.startWrite();
        try {
            output.write(stored);
            file.finishWrite(output);
        } catch (IOException error) {
            file.failWrite(output);
            throw error;
        }
    }

    /** 0 when there is none. */
    long lastWritten() {
        return file.getBaseFile().lastModified();
    }

    /** Makes room for a new file without giving the old one up: what cannot be read now may be readable later. */
    void setAside() {
        File base = file.getBaseFile();
        if (!base.renameTo(new File(base.getPath() + ASIDE))) file.delete(); // otherwise nothing could be stored any more
    }

    static SecretFile asideOf(Context context, String name) {
        return new SecretFile(context, name + ASIDE);
    }

    void delete() {
        file.delete();
    }
}
