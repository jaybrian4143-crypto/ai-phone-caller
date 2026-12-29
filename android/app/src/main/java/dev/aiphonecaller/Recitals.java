package dev.aiphonecaller;

import android.content.Context;
import android.util.Log;

import dev.aiphonecaller.core.AiConversation.Words;
import dev.aiphonecaller.core.Core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The sound of the words that the AI has to say exactly as the user has decided. Spoken once by every service, because
 * each has a voice of its own, and kept encrypted, because the reason in the opening can be private.
 */
final class Recitals {
    private static final String PREFIX = "speech-";
    /** From 0.17, in another form. */
    private static final String OLD_PREFIX = "words-";

    private Recitals() {}

    /** Null when these words have not been spoken yet. */
    static Words load(Context context, AiService service, String text) throws IOException {
        byte[] sound = new SecretFile(context, nameOf(service, text)).readBytes();
        return sound == null ? null : new Words(text, sound);
    }

    /** Takes some seconds for every new text. The message of the exception is a reason from the core. */
    static synchronized void prepare(Context context, AiService service, String apiKey, List<String> texts) throws IOException {
        speak(context, service, apiKey, texts);
        // The settings of now stay usable until the new ones are stored.
        AiService before = AiService.chosen(context);
        List<String> needed = Stream.concat(texts.stream().map(text -> nameOf(service, text)),
                Answering.load(context).words(context).stream().map(text -> nameOf(before, text))).collect(Collectors.toList());
        String[] others = context.getNoBackupFilesDir().list((folder, name) -> name.startsWith(OLD_PREFIX)
                || name.startsWith(PREFIX) && !needed.contains(name));
        for (int i = 0; others != null && i < others.length; ++i) new SecretFile(context, others[i]).delete();
    }

    private static void speak(Context context, AiService service, String apiKey, List<String> texts) throws IOException {
        for (String text : texts) {
            if (new SecretFile(context, nameOf(service, text)).lastWritten() != 0) continue;
            String[] problem = new String[1];
            byte[] sound = Core.recite(service.id, apiKey, text, problem);
            if (sound == null) throw new IOException(problem[0]);
            new SecretFile(context, nameOf(service, text)).writeBytes(sound);
        }
    }

    /** After an update of the app the words can be others. Only adds what is missing. Not for the main thread. */
    static synchronized void prepareAgain(Context context) {
        try {
            Answering wanted = Answering.load(context);
            AiService service = AiService.chosen(context);
            KeyVault vault = service.vault(context);
            if (wanted.isLive() && vault.hasKey()) speak(context, service, vault.load(), wanted.words(context));
        } catch (IOException | GeneralSecurityException notNow) {
            Log.w("AiRing", "the words are not ready"); // the next caller lets the phone ring, and the user is told
        }
    }

    private static String nameOf(AiService service, String text) {
        try {
            String whole = service == AiService.OPENAI ? text : service.id + '\n' + text; // those of OpenAI are there already
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(whole.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder(PREFIX);
            for (int i = 0; i < 12; ++i) name.append(String.format("%02x", hash[i]));
            return name.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
