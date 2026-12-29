package dev.aiphonecaller.core;

import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;

/**
 * One conversation between the other party of a call and the AI. The Rust core decides everything;
 * this class only moves the sound between it and the call.
 */
public final class AiConversation implements AutoCloseable {
    /** 20 ms of mono 16-bit PCM at 24 kHz. The core uses the same size. */
    public static final int FRAME_BYTES = 960;

    public enum End { CALL_OVER, ENDED_BY_AI, CONNECTION_LOST, STOPPED }

    /** Told what happens, on the thread that runs the conversation. */
    public interface Listener {
        /** The other party has answered. */
        void onAnswered();

        /** Loudness of both sides in percent, for every frame. */
        void onLevels(int heard, int spoken);

        /** The sound of both sides, for every frame. The arrays are used again afterwards. */
        void onSound(byte[] heard, byte[] spoken);

        /** Something from the core: one of the names of Topic, what was said if it is about that, and a text. */
        void onNews(String topic, String item, String text);
    }

    private static final int ENDED_BY_AI = 1;
    private static final int CONNECTION_LOST = 2;
    /** How long to wait for sound before looking after the connection and the user. */
    private static final int LOOK_EVERY_MS = 200;
    private static final int WRITE_DOWN_WITHIN_MS = 8_000;

    /** Words that the user has decided on, with their sound from {@link Core#recite}. */
    public record Words(String text, byte[] sound) {}

    /** From an assistant that follows the call.
     *  @param by what it is called
     *  @param text null to end the call
     *  @param atOnce whether the AI breaks off what it is saying */
    public record Note(String by, String text, boolean atOnce) {}

    private long session;
    private volatile boolean isRefused;
    /** The conversation belongs to the thread of the call, so that one takes them out. */
    private final Queue<Note> notes = new ConcurrentLinkedQueue<>();

    /** Starts connecting. Call {@link #awaitReady} before anything else.
     *  @param service one of the names in service.rs
     *  @param topic helps to understand rare words */
    public AiConversation(String service, String apiKey, String instructions, String topic) {
        session = Core.open(service, apiKey, instructions, topic, null, null, null, null);
    }

    /** For a call that comes in. The caller first hears the opening, and nothing of what they say is passed on before its end. */
    public AiConversation(String service, String apiKey, String instructions, String topic, Words opening, Words notAvailable) {
        session = Core.open(service, apiKey, instructions, topic, opening.text(), opening.sound(), notAvailable.text(), notAvailable.sound());
    }

    /** Returns when the AI is ready to talk. The message of an exception is a reason from the core. */
    public synchronized void awaitReady(int seconds) throws IOException {
        String problem = Core.awaitReady(session(), seconds);
        if (problem != null) throw new IOException(problem);
    }

    /** Whether the AI is still there. For the time between {@link #awaitReady} and {@link #run}. */
    public synchronized boolean isConnected() {
        return Core.check(session()) != CONNECTION_LOST;
    }

    /**
     * Blocks until the call ends. The first frame from the other party starts the conversation;
     * until then a lost connection or the user can still end it.
     */
    public synchronized End run(ParcelFileDescriptor fromOtherParty, OutputStream toOtherParty, BooleanSupplier keepGoing,
                                Listener listener) throws IOException {
        StructPollfd sound = new StructPollfd();
        sound.fd = fromOtherParty.getFileDescriptor();
        sound.events = (short) OsConstants.POLLIN;
        byte[] heard = new byte[FRAME_BYTES];
        byte[] spoken = new byte[FRAME_BYTES];
        int filled = 0;
        boolean answered = false;
        while (keepGoing.getAsBoolean()) {
            if (isRefused) Core.refuseConnection(session());
            isRefused = false;
            for (Note note; (note = notes.poll()) != null; ) {
                if (note.text() == null) Core.wrapUp(session());
                else Core.guide(session(), note.text(), note.atOnce());
                listener.onNews(note.text() == null ? "wrapped_up" : "guided", note.by(), note.text() == null ? "" : note.text());
            }
            int progress;
            boolean whole = false;
            try {
                if (Os.poll(new StructPollfd[] {sound}, LOOK_EVERY_MS) > 0) {
                    int count = Os.read(sound.fd, heard, filled, FRAME_BYTES - filled);
                    if (count <= 0) return over(keepGoing);
                    filled += count;
                    if (filled < FRAME_BYTES) continue;
                    filled = 0;
                    whole = true;
                }
            } catch (ErrnoException error) {
                throw error.rethrowAsIOException();
            }
            if (whole && !answered) {
                answered = true;
                listener.onAnswered();
            }
            progress = whole ? Core.step(session(), heard, spoken) : Core.check(session());
            tellNews(listener);
            if (progress == CONNECTION_LOST) return End.CONNECTION_LOST;
            if (!whole) continue;
            listener.onLevels(Core.level(heard), Core.level(spoken));
            listener.onSound(heard, spoken);
            try {
                toOtherParty.write(spoken);
            } catch (IOException callOver) {
                return over(keepGoing);
            }
            if (progress == ENDED_BY_AI) return End.ENDED_BY_AI;
        }
        return End.STOPPED;
    }

    /** The user does not want to talk to the caller now. From any thread, during {@link #run}. */
    public void refuse() {
        isRefused = true;
    }

    /** From any thread, during {@link #run}. */
    public void pass(Note note) {
        notes.add(note);
    }

    /** The pipe also closes when the user hangs up. */
    private static End over(BooleanSupplier keepGoing) {
        return keepGoing.getAsBoolean() ? End.CALL_OVER : End.STOPPED;
    }

    /** After the call: waits a moment until the last words of the other party are written down as well. False when that did not work. */
    public synchronized boolean finish(Listener listener) {
        Core.finish(session());
        tellNews(listener);
        for (int waited = 0; Core.isComplete(session()) == 0 && waited < WRITE_DOWN_WITHIN_MS; waited += 50) {
            SystemClock.sleep(50);
            Core.check(session());
            tellNews(listener);
        }
        boolean isComplete = Core.isComplete(session()) != 0;
        Core.conclude(session());
        tellNews(listener);
        return isComplete;
    }

    private void tellNews(Listener listener) {
        String[] news = Core.takeLog(session());
        for (int i = 0; news != null && i < news.length; i += 3) listener.onNews(news[i], news[i + 1], news[i + 2]);
    }

    @Override
    public synchronized void close() {
        if (session != 0) Core.close(session);
        session = 0;
    }

    private long session() {
        if (session == 0) throw new IllegalStateException("closed");
        return session;
    }
}
