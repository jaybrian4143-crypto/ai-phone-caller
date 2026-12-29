package dev.aiphonecaller.helper;

import android.media.AudioRecord;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import dev.aiphonecaller.ICallHelper;
import dev.aiphonecaller.core.AiConversation;
import dev.aiphonecaller.core.Core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Connects an answered call with the app through two pipes: mono 16-bit PCM at 24 kHz, in frames
 * of 20 ms. Sound passes only as long as it is certain that this is the call of the app.
 */
final class CallBridge implements AutoCloseable {
    private static final int LOOK_EVERY_MS = 300;
    /** A look takes about a tenth of a second. One that is not certain, or takes long, silences both directions. */
    private static final long CERTAIN_FOR_MS = 1_000;
    private static final long GIVE_UP_AFTER_MS = 6_000;
    /** Android may move the sound to another device at any time. Until it is back in the call, the AI is silent. */
    private static final int CHECK_ROUTE_EVERY_FRAMES = 10;
    private static final long ROUTE_WITHIN_MS = 3_000;

    private final CallSound sound;
    private final OwnCall call;
    private final Consumer<String> report;
    private final OutputStream toApp;
    private final InputStream fromApp;
    private final Thread listener = new Thread(this::listen, "listener");
    private final Thread speaker = new Thread(this::speak, "speaker");
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean running = true;
    private volatile long certainAt; // 0 while it is not certain
    private volatile boolean broken;

    CallBridge(CallSound sound, OwnCall call, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp,
               Consumer<String> report) {
        this.sound = sound;
        this.call = call;
        this.report = report;
        this.toApp = new ParcelFileDescriptor.AutoCloseOutputStream(toApp);
        this.fromApp = new ParcelFileDescriptor.AutoCloseInputStream(fromApp);
    }

    /**
     * Returns when the conversation is over, with one of the outcomes of ICallHelper. The app does not
     * know yet: it learns from the closed pipe, and asks for the outcome right after that.
     */
    int run(BooleanSupplier goOn, long longestMs) throws InterruptedException {
        long lastCertain = SystemClock.elapsedRealtime();
        long end = lastCertain + longestMs;
        certainAt = lastCertain;
        listener.start();
        speaker.start();
        while (goOn.getAsBoolean() && !finished.await(LOOK_EVERY_MS, TimeUnit.MILLISECONDS)) {
            long begun = SystemClock.elapsedRealtime();
            int standing = call.standing();
            certainAt = standing == PhoneCalls.TALKING ? begun : 0;
            if (standing == PhoneCalls.TALKING) lastCertain = begun;
            else if (standing != PhoneCalls.UNKNOWN) break;
            else if (begun - lastCertain > GIVE_UP_AFTER_MS) return ICallHelper.LOST_SIGHT;
            if (begun > end) return ICallHelper.TIME_LIMIT;
            String news = sound.describe();
            if (news != null) report.accept(news);
            String leak = sound.leak();
            if (leak != null) {
                report.accept("WARNING: " + leak);
                return ICallHelper.SOUND_FAILED;
            }
        }
        if (!broken) return ICallHelper.ANSWERED;
        int standing = call.standing(); // the sound also stops working when the other party hangs up
        return standing == PhoneCalls.TALKING || standing == PhoneCalls.UNKNOWN ? ICallHelper.SOUND_FAILED : ICallHelper.ANSWERED;
    }

    /** Stops the sound and tells the app that it is over. */
    @Override
    public void close() throws IOException {
        running = false;
        try {
            listener.join(1500);
            toApp.close(); // the app closes its side then, which lets the speaker end
            speaker.join(1500);
        } catch (InterruptedException tooEarly) {
            Thread.currentThread().interrupt();
        } finally {
            toApp.close();
            fromApp.close();
        }
    }

    private void listen() {
        AudioRecord record = null;
        try {
            record = sound.openListener();
            byte[] frame = new byte[AiConversation.FRAME_BYTES];
            long begun = SystemClock.elapsedRealtime();
            boolean isSilent = true;
            while (running) {
                int count = record.read(frame, 0, frame.length);
                if (count < 0) throw new IOException("read " + count);
                if (isSilent && Core.level(frame) > 0) {
                    isSilent = false; // whether anything arrives at all is the first question when something is wrong
                    report.accept("first sound after " + (SystemClock.elapsedRealtime() - begun) + " ms");
                }
                if (isCertain()) toApp.write(frame, 0, count); // without sound the conversation stands still
            }
        } catch (IOException | RuntimeException error) {
            if (running && !isClosedPipe(error)) fail("listening failed", error);
        } finally {
            if (record != null) sound.close(record);
            finished.countDown();
        }
    }

    private void speak() {
        CallSound.Speaker speaker = null;
        try {
            speaker = sound.openSpeaker();
            byte[] frame = new byte[AiConversation.FRAME_BYTES];
            short[] output = new short[Core.CALL_FRAME_SAMPLES];
            short previous = 0;
            boolean inCall = false;
            long inCallAt = SystemClock.elapsedRealtime();
            for (int i = 0; running && fromApp.readNBytes(frame, 0, frame.length) == frame.length; ++i) {
                if (!inCall || i % CHECK_ROUTE_EVERY_FRAMES == 0) {
                    long now = SystemClock.elapsedRealtime();
                    inCall = speaker.reachesCall();
                    if (inCall) inCallAt = now;
                    else if (now - inCallAt > ROUTE_WITHIN_MS) throw new IOException("sound does not go into the call");
                }
                if (!inCall || !isCertain()) Arrays.fill(frame, (byte) 0);
                previous = Core.toCallFormat(frame, output, previous);
                speaker.play(output);
            }
        } catch (IOException | RuntimeException error) {
            if (running) fail("speaking failed", error);
        } finally {
            if (speaker != null) speaker.close();
            finished.countDown();
        }
    }

    private void fail(String what, Exception error) {
        broken = true;
        report.accept(what + ": " + error.getMessage());
    }

    private boolean isCertain() {
        long since = certainAt;
        return running && since != 0 && SystemClock.elapsedRealtime() - since < CERTAIN_FOR_MS;
    }

    private static boolean isClosedPipe(Exception error) {
        return error.getMessage() != null && error.getMessage().contains("EPIPE");
    }
}
