package dev.aiphonecaller.helper;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import dev.aiphonecaller.BuildConfig;
import dev.aiphonecaller.ICallHelper;
import dev.aiphonecaller.OtherApp;
import dev.aiphonecaller.core.AiConversation;
import dev.aiphonecaller.core.Core;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Runs in a separate process that Shizuku starts with the adb shell identity. Only this process can
 * reach the audio of a cellular call. It offers call functions only and never runs commands that
 * the app hands to it.
 *
 * It is started as a daemon on purpose: otherwise Shizuku would end it together with the app, and
 * nobody would be left to hang up.
 */
public final class CallHelper extends ICallHelper.Stub {
    private static final String TAG = "AiCallHelper";

    private static final long ANSWER_TIMEOUT_MS = 45_000;
    private static final int LONGEST_TALK_SECONDS = 600;
    /** From the claim until the app has answered the call. */
    private static final long JOIN_WITHIN_MS = 10_000;
    /** Until an answered call shows up as such in the list. */
    private static final long TALKING_WITHIN_MS = 5_000;
    private static final long MUTE_AGAIN_AFTER_MS = 20;
    /** In a row. A single one can be Telecom turning the microphone on right then. */
    private static final int MUTE_ATTEMPTS = 3;
    /** Another app that is in a call already gets the sound of the helper a moment after it was asked for. Nobody has answered yet. */
    private static final long HELD_WITHIN_MS = 3_000;
    /** At the answer the other app stops the dial tone and begins to talk and listen. */
    private static final long CHANGING_FOR_MS = 500;
    /** The other side of the queue looks into it at least every MUTE_AGAIN_AFTER_MS. */
    private static final long HAND_OVER_WITHIN_MS = 1_000;
    /** Other apps whose calls it may hold. In the preview only the line inside the phone. */
    private static final Set<String> APPS = BuildConfig.DEBUG ? Set.of(BuildConfig.APPLICATION_ID) : OtherApp.packages();
    /** Keeps emergency and service short codes out. */
    private static final Pattern FULL_NUMBER = Pattern.compile("\\+?[0-9]{8,15}");

    private final Context context;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final StringBuilder progress = new StringBuilder();
    private volatile long current; // the request that is or was carried out last
    private volatile int outcome;

    /** Held while deciding whether to dial: a request that was cancelled must not be dialed any more. */
    private final Object gate = new Object();
    private long cancelled; // this request and all before it
    private OwnCall call;   // the last one; settled once it is over
    /** What to do once the app has answered the ringing call. */
    private volatile SynchronousQueue<Work> joined;

    private IBinder client;
    private volatile boolean endsDebugging;

    /** Shizuku looks for this constructor. */
    public CallHelper(Context context) {
        this.context = new ShellContext(context);
        // Looking at the calls here also proves that the Rust core works in this process, before any call.
        Log.i(TAG, "started, uid " + android.os.Process.myUid() + "; calls on the phone: " + Core.phoneOccupied(PhoneCalls.list()));
    }

    @Override
    public void destroy() {
        hangUpAndExit("asked to stop");
    }

    @Override
    public synchronized void attach(IBinder newClient, boolean endsDebugging) throws RemoteException {
        newClient.linkToDeath(() -> {
            synchronized (this) {
                if (client != newClient) return; // an older run of the app
            }
            hangUpAndExit("the app is gone");
        }, 0);
        client = newClient;
        this.endsDebugging = endsDebugging;
    }

    /** The sound and the guard of a call end before this helper is free, so nothing is cut short here. */
    @Override
    public void finish() {
        new Thread(() -> {
            while (!busy.compareAndSet(false, true)) SystemClock.sleep(50);
            Log.i(TAG, "not needed any more");
            exit();
        }, "finish").start();
    }

    @Override
    public boolean allowDebuggingSwitch() {
        return carriedOut("pm", "grant", BuildConfig.APPLICATION_ID, "android.permission.WRITE_SECURE_SETTINGS");
    }

    @Override
    public void startCall(long request, String number, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, int longestSeconds) {
        long longestMs = Math.max(10, Math.min(longestSeconds, LONGEST_TALK_SECONDS)) * 1000L;
        boolean accepted = FULL_NUMBER.matcher(number).matches();
        if (!accepted) report("refused: not a full phone number");
        carryOut(accepted, request, toApp, fromApp, () -> placeCall(request, number, toApp, fromApp, longestMs));
    }

    @Override
    public void startDryRun(long request, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp) {
        carryOut(true, request, toApp, fromApp, () -> dryRun(request, toApp, fromApp));
    }

    @Override
    public boolean hangUp(long request) {
        report("hang up requested");
        OwnCall mine;
        synchronized (gate) {
            cancelled = Math.max(cancelled, request);
            mine = request == current ? call : null; // a late request must not end the next call
        }
        boolean isOver = mine == null || mine.end();
        if (mine != null) stopWaiting();
        return isOver;
    }

    /** Nobody is going to join a claimed call any more, so the helper is free for the next one. */
    private void stopWaiting() {
        SynchronousQueue<Work> waiting = joined;
        if (waiting != null) handOver(waiting, () -> { });
    }

    private static boolean handOver(SynchronousQueue<Work> waiting, Work work) {
        try {
            return waiting.offer(work, HAND_OVER_WITHIN_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public int getOutcome(long request) {
        synchronized (gate) {
            if (request != current) return REFUSED;
            return call != null && call.wasHandedOver() ? HANDED_OVER : outcome;
        }
    }

    @Override
    public boolean allowCallControl(boolean allow) {
        return carriedOut("cmd", "appops", "set", BuildConfig.APPLICATION_ID, "MANAGE_ONGOING_CALLS", allow ? "allow" : "default");
    }

    /** For the fixed commands in this class and nothing else. */
    private boolean carriedOut(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(new File("/dev/null")).start();
            if (process.waitFor(5, TimeUnit.SECONDS)) return process.exitValue() == 0;
            process.destroy();
        } catch (IOException | InterruptedException error) {
            report("a command could not be carried out");
        }
        return false;
    }

    @Override
    public String getLog() {
        synchronized (progress) {
            return progress.toString();
        }
    }

    private interface Work {
        void run() throws Exception;
    }

    /** One thing at a time. Whatever happens, the pipes are closed at the end, which the app waits for. */
    private void carryOut(boolean accepted, long request, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, Work work) {
        if (!accepted || !busy.compareAndSet(false, true)) {
            if (accepted) report("refused: still busy with a call");
            close(toApp);
            close(fromApp);
            return;
        }
        begin(request);
        work(toApp, fromApp, work);
    }

    private void work(ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, Work work) {
        new Thread(() -> {
            try {
                work.run();
            } catch (Exception error) {
                report("failed: " + error.getClass().getSimpleName());
            } finally {
                close(toApp);
                close(fromApp);
                busy.set(false);
            }
        }, "work").start();
    }

    private void begin(long request) {
        synchronized (progress) {
            progress.setLength(0);
        }
        synchronized (gate) {
            current = request;
            outcome = PENDING;
            call = null; // the one before is settled, otherwise this would still be busy
        }
    }

    private void placeCall(long request, String number, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, long longestMs) throws Exception {
        int occupied = Core.phoneOccupied(PhoneCalls.list());
        if (occupied != 0) {
            outcome = occupied > 0 ? BUSY : UNREADABLE;
            report(occupied > 0 ? "refused: there is another call" : "refused: the list of calls cannot be read");
            return;
        }
        AudioManager audio = CallAudio.manager(context);
        OwnCall mine;
        synchronized (gate) {
            if (request <= cancelled) {
                report("cancelled before dialing");
                return;
            }
            mine = call = OwnCall.toDial(audio, ANSWER_TIMEOUT_MS + longestMs, this::report);
        }
        carry(mine, request, () -> mine.dial(number), toApp, fromApp, longestMs);
    }

    /** From the placing of a call to its end. */
    private void carry(OwnCall mine, long request, Work placing, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, long longestMs) throws Exception {
        try {
            placing.run();
            if (!waitForAnswer(mine, request)) return;
            report("answered");
            talk(mine, request, toApp, fromApp, longestMs);
        } finally {
            close(toApp); // lets the app go on while the call is being ended
            close(fromApp);
            mine.endForCertain();
        }
    }

    /** Carries the sound of a call that both sides are in now. */
    private void talk(OwnCall mine, long request, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, long longestMs) throws Exception {
        outcome = SOUND_FAILED; // unless it turns out otherwise
        if (!mine.muteMicrophone()) {
            report("WARNING: the microphone could not be muted");
            return;
        }
        try (CallBridge bridge = new CallBridge(mine.sound(context), mine, toApp, fromApp, this::report)) {
            outcome = bridge.run(() -> !isCancelled(request), longestMs); // known before the pipes are closed
            report("the conversation is over, reason " + outcome);
        }
    }

    @Override
    public boolean claimRinging(long request, String id) {
        return claim(request, id, null);
    }

    @Override
    public boolean claimAppCall(long request, String id, String app) {
        return APPS.contains(app) && claim(request, id, app);
    }

    /** @param app null for a call of the SIM card */
    private boolean claim(long request, String id, String app) {
        OwnCall mine = hold(request, id, app, true);
        if (mine == null) return false;
        SynchronousQueue<Work> next = new SynchronousQueue<>();
        joined = next;
        new Thread(() -> attend(mine, next), "work").start();
        return true;
    }

    /** Gets ready for a call of the user, without the room in it. It is still theirs. Null, with nothing changed, when it is not the right one.
     *  @param rings whether it has come in; otherwise the user is placing it */
    private OwnCall hold(long request, String id, String app, boolean rings) {
        if (!busy.compareAndSet(false, true)) return null;
        OwnCall mine = null;
        boolean isHeld = false;
        try {
            begin(request);
            byte[] list = PhoneCalls.list();
            if ((rings ? Core.ringsAlone(list, id, app) : Core.placedAlone(list, id, app)) != 1) {
                report("refused: not the only call, or in another state");
                return null;
            }
            AudioManager audio = CallAudio.manager(context);
            AppSound sound = app == null ? null : new AppSound(context, audio, context.getPackageManager().getPackageUid(app, 0));
            synchronized (gate) {
                mine = call = OwnCall.ofUser(audio, id, app, sound, this::report);
                if (request <= cancelled) return null; // and gives the sound back
            }
            isHeld = mine.muteMicrophone();
            return isHeld ? mine : null;
        } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | RuntimeException error) {
            report("failed: " + error.getClass().getSimpleName());
            return null;
        } finally {
            if (!isHeld) {
                if (mine != null) mine.leave("the call was left alone");
                busy.set(false);
            }
        }
    }

    @Override
    public boolean takeAppCall(long request, String id, String app, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, int longestSeconds) {
        long longestMs = Math.max(10, Math.min(longestSeconds, LONGEST_TALK_SECONDS)) * 1000L;
        OwnCall mine = APPS.contains(app) ? hold(request, id, app, false) : null;
        if (mine == null) {
            close(toApp);
            close(fromApp);
            return false;
        }
        mine.takeOn(ANSWER_TIMEOUT_MS + longestMs);
        work(toApp, fromApp, () -> carry(mine, request, () -> report("taken over from the user"), toApp, fromApp, longestMs));
        return true;
    }

    /** Waits until the app has answered, and carries the conversation then. */
    private void attend(OwnCall mine, SynchronousQueue<Work> next) {
        try {
            Work work = null;
            int failed = 0;
            for (long end = SystemClock.elapsedRealtime() + JOIN_WITHIN_MS; work == null && SystemClock.elapsedRealtime() < end; ) {
                work = next.poll(MUTE_AGAIN_AFTER_MS, TimeUnit.MILLISECONDS);
                // Telecom turns the microphone on as soon as the call is answered, half a second before the caller hears anything.
                if (work != null) break;
                failed = mine.muteMicrophone() ? 0 : failed + 1;
                if (failed < MUTE_ATTEMPTS) continue;
                mine.leave("the microphone cannot be turned off"); // the app then ends the call, if it has answered it
                break;
            }
            joined = null;
            if (work == null) mine.leave("the app has not answered");
            else work.run();
        } catch (Exception error) {
            report("failed: " + error.getClass().getSimpleName());
        } finally {
            mine.endForCertain(); // does nothing to a call that is not ours
            busy.set(false);
        }
    }

    @Override
    public void joinCall(long request, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp, int longestSeconds) {
        long longestMs = Math.max(10, Math.min(longestSeconds, LONGEST_TALK_SECONDS)) * 1000L;
        OwnCall mine;
        SynchronousQueue<Work> waiting = joined;
        synchronized (gate) {
            mine = request == current && request > cancelled ? call : null;
        }
        boolean accepted = false;
        if (mine != null && waiting != null) {
            mine.takeOn(longestMs + JOIN_WITHIN_MS);
            accepted = handOver(waiting, () -> {
                int failed = 0;
                try {
                    for (long end = SystemClock.elapsedRealtime() + TALKING_WITHIN_MS; mine.standing() != PhoneCalls.TALKING; SystemClock.sleep(20)) {
                        failed = mine.muteMicrophone() ? 0 : failed + 1;
                        if (failed >= MUTE_ATTEMPTS) {
                            report("WARNING: the microphone could not be muted");
                            return; // which ends the call
                        }
                        if (isCancelled(request) || SystemClock.elapsedRealtime() > end) return;
                    }
                    report("joined");
                    talk(mine, request, toApp, fromApp, longestMs);
                } finally {
                    close(toApp);
                    close(fromApp);
                }
            });
        }
        if (accepted) return;
        report("refused: there is no such call to join");
        close(toApp);
        close(fromApp);
        if (mine != null) mine.endForCertain();
    }

    @Override
    public void release(long request) {
        OwnCall mine;
        synchronized (gate) {
            cancelled = Math.max(cancelled, request);
            mine = request == current ? call : null;
        }
        if (mine == null) return;
        mine.leave("left to the user");
        stopWaiting();
    }

    @Override
    public String getCall(long request) {
        synchronized (gate) {
            return request == current && call != null ? call.id() : null;
        }
    }

    private boolean waitForAnswer(OwnCall mine, long request) {
        boolean ringing = false;
        String leak = null;
        long sealedAt = SystemClock.elapsedRealtime();
        for (long end = sealedAt + ANSWER_TIMEOUT_MS; SystemClock.elapsedRealtime() < end; SystemClock.sleep(200)) {
            if (isCancelled(request)) return false;
            switch (mine.standing()) {
                case PhoneCalls.TALKING -> {
                    return isSealed(mine);
                }
                case PhoneCalls.CALLING -> {
                    if (!ringing) report("ringing");
                    ringing = true;
                    mine.muteMicrophone(); // before the answer, so that nothing from here gets through at first
                    String news = mine.describe();
                    if (news != null) report(news);
                    String now = mine.leak();
                    if (!Objects.equals(now, leak)) report(now == null ? "the other app is held" : "not held yet: " + now);
                    leak = now;
                    if (leak == null) sealedAt = SystemClock.elapsedRealtime();
                    else if (SystemClock.elapsedRealtime() - sealedAt > HELD_WITHIN_MS && !isSealed(mine)) return false; // better no call than one with the room in it
                }
                case PhoneCalls.UNKNOWN -> {
                    if (mine.isUntraceable()) {
                        outcome = UNTRACEABLE;
                        report("WARNING: there is a call, but it cannot be told whose it is");
                        return false;
                    }
                }
                default -> {
                    outcome = mine.wasPlaced() ? NOT_ANSWERED : NOT_PLACED;
                    report(mine.wasPlaced() ? "the call ended before an answer" : "the call was not placed");
                    return false;
                }
            }
        }
        outcome = NOT_ANSWERED;
        report("no answer");
        return false;
    }

    /** Whether nothing of the room gets into the call. If something does, the call has to end. */
    private boolean isSealed(OwnCall mine) {
        String leak;
        for (long end = SystemClock.elapsedRealtime() + CHANGING_FOR_MS; (leak = mine.leak()) != null; SystemClock.sleep(20)) {
            if (SystemClock.elapsedRealtime() < end) continue;
            outcome = SOUND_FAILED;
            report("WARNING: " + leak);
            return false;
        }
        return true;
    }

    private void dryRun(long request, ParcelFileDescriptor toApp, ParcelFileDescriptor fromApp) throws InterruptedException {
        int[] heard = new int[2]; // frames, peak
        Thread listener = new Thread(() -> measure(fromApp, heard), "dry-listener");
        listener.start();
        try (OutputStream silence = new ParcelFileDescriptor.AutoCloseOutputStream(toApp)) {
            byte[] frame = new byte[AiConversation.FRAME_BYTES];
            long next = SystemClock.elapsedRealtime();
            for (int i = 0; i < 500 && !isCancelled(request); ++i) {
                silence.write(frame);
                next += 20;
                SystemClock.sleep(Math.max(0, next - SystemClock.elapsedRealtime()));
            }
        } catch (IOException stopped) {
            report("dry run stopped early");
        }
        listener.join(2000);
        report("dry run: frames=" + heard[0] + " peak=" + heard[1] * 100 / 32768 + "%");
    }

    private static void measure(ParcelFileDescriptor fromApp, int[] heard) {
        byte[] frame = new byte[AiConversation.FRAME_BYTES];
        short[] output = new short[Core.CALL_FRAME_SAMPLES];
        short previous = 0;
        try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(fromApp)) {
            while (input.readNBytes(frame, 0, frame.length) == frame.length) {
                ++heard[0];
                previous = Core.toCallFormat(frame, output, previous); // as in a real call
                for (short sample : output) heard[1] = Math.max(heard[1], Math.abs(sample));
            }
        } catch (IOException closed) {
            // The app is done.
        }
    }

    private boolean isCancelled(long request) {
        synchronized (gate) {
            return request <= cancelled;
        }
    }

    private void report(String line) {
        Log.i(TAG, line);
        synchronized (progress) {
            progress.append(line).append('\n');
        }
    }

    private static void close(ParcelFileDescriptor pipe) {
        try {
            pipe.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private void hangUpAndExit(String reason) {
        Log.i(TAG, reason);
        OwnCall mine;
        synchronized (gate) {
            cancelled = Long.MAX_VALUE;
            mine = call;
        }
        if (mine != null) mine.endForCertain();
        exit();
    }

    /** Switching debugging off ends this process as well, together with Shizuku. */
    private void exit() {
        Log.i(TAG, "exit");
        if (endsDebugging) carriedOut("settings", "put", "global", "adb_enabled", "0");
        System.exit(0);
    }
}
