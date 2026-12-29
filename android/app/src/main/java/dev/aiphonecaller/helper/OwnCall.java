package dev.aiphonecaller.helper;

import android.content.Context;
import android.media.AudioManager;
import android.os.SystemClock;

import dev.aiphonecaller.core.Core;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The one call that the app has placed, answered or taken over from the user, until it is over. Android gives every call an id;
 * from the moment this one shows up in the list, everything here goes by that id. A call of the user is
 * never touched, and once the user takes this or another call, this one is left to them as well.
 */
final class OwnCall {
    private static final long APPEARS_WITHIN_MS = 8_000;
    private static final long TRY_AGAIN_AFTER_MS = 5_000;
    private static final long COMMAND_WITHIN_MS = 5_000;

    // Results of Core.endStep.
    private static final int SEND = 1;
    private static final int OVER = 2;
    private static final int HAND_OVER = 3;
    private static final int GIVE_UP = 4;

    private final AudioManager audio;
    private final Consumer<String> report;
    private final CountDownLatch settled = new CountDownLatch(1);
    /** Held while looking: a list from before the call showed up must not be searched for its id. */
    private final Object eyes = new Object();
    private volatile String id;
    private volatile long dialedAt; // 0 until the command to dial is over, however it went
    private volatile boolean handedOver;
    /** Whether the app has placed, answered or taken it over. Until then it is a call of the user. */
    private volatile boolean isOurs;
    private boolean muted;
    private boolean mutedBefore;
    /** Only for a call of another app: its package, and its sound. Null for a call of the SIM card. */
    private final String app;
    private final AppSound sound;

    private OwnCall(AudioManager audio, String app, AppSound sound, Consumer<String> report) {
        this.audio = audio;
        this.app = app;
        this.sound = sound;
        this.report = report;
    }

    /** A call that is about to be dialed. Ends itself after the given time, independently of everything else. */
    static OwnCall toDial(AudioManager audio, long longestMs, Consumer<String> report) {
        OwnCall call = new OwnCall(audio, null, null, report);
        call.isOurs = true;
        call.endAfter(longestMs);
        return call;
    }

    /** A call of the user, who has not answered it yet or is only placing it. See {@link #takeOn}.
     *  @param app the other app that it belongs to, whose sound is held already; both null for the SIM card */
    static OwnCall ofUser(AudioManager audio, String id, String app, AppSound sound, Consumer<String> report) {
        OwnCall call = new OwnCall(audio, app, sound, report);
        call.id = id;
        return call;
    }

    CallSound sound(Context shellContext) {
        return sound != null ? sound : CallSound.ofPhone(shellContext, audio);
    }

    /** See {@link CallSound#leak}. Null as well for the SIM card, whose microphone is turned off. */
    String leak() {
        return sound == null ? null : sound.leak();
    }

    /** See {@link CallSound#describe}. */
    String describe() {
        return sound == null ? null : sound.describe();
    }

    /** From here on it is up to the app: it has answered the call, or the user has placed it for the AI. */
    void takeOn(long longestMs) {
        isOurs = true;
        endAfter(longestMs);
    }

    String id() {
        return id;
    }

    private void endAfter(long longestMs) {
        Thread guard = new Thread(() -> {
            try {
                if (settled.await(longestMs, TimeUnit.MILLISECONDS)) return;
            } catch (InterruptedException tooEarly) {
                // Better to end the call early than not at all.
            }
            report.accept("time limit reached");
            endForCertain();
        }, "guard");
        guard.setDaemon(true);
        guard.start();
    }

    /** Looks for the call from the start, because it can show up before the command has returned. */
    void dial(String number) throws IOException, InterruptedException {
        boolean accepted = false;
        try {
            Process command = start("am", "start", "-a", "android.intent.action.CALL", "-d", "tel:" + number);
            long end = SystemClock.elapsedRealtime() + COMMAND_WITHIN_MS;
            while (!command.waitFor(100, TimeUnit.MILLISECONDS) && SystemClock.elapsedRealtime() < end) standing();
            accepted = !command.isAlive() && command.exitValue() == 0;
            command.destroy();
        } finally {
            dialedAt = SystemClock.elapsedRealtime();
        }
        report.accept(accepted ? "dialing" : "the phone did not accept the command to dial");
    }

    /** Whether the call has shown up at all. */
    boolean wasPlaced() {
        return id != null;
    }

    /** Whether the user has taken over, so that the call may still exist. */
    boolean wasHandedOver() {
        return handedOver;
    }

    /** Whether it has not shown up in time. If there is a call nevertheless, nobody can tell whose it is. */
    boolean isUntraceable() {
        return id == null && isLate();
    }

    /** One of the constants of PhoneCalls. */
    int standing() {
        synchronized (eyes) {
            byte[] list = PhoneCalls.list();
            if (id == null && !isLate()) id = Core.placedCall(list);
            if (id != null) return Core.callStanding(list, id);
            return isLate() && Core.phoneOccupied(list) == 0 ? PhoneCalls.GONE : PhoneCalls.UNKNOWN;
        }
    }

    private boolean isLate() {
        return dialedAt != 0 && SystemClock.elapsedRealtime() - dialedAt > APPEARS_WITHIN_MS;
    }

    /** Keeps the surroundings of the phone out of the call until it is over or the user takes over. */
    synchronized boolean muteMicrophone() {
        if (settled.getCount() == 0) return false;
        if (sound != null) return sound.isHeld();
        if (!muted) mutedBefore = audio.isMicrophoneMute();
        muted = true;
        // The phone may have changed it by itself when the call was answered.
        if (!audio.isMicrophoneMute()) audio.setMicrophoneMute(true);
        return audio.isMicrophoneMute();
    }

    /** Ends the call if that is still up to the app. False when it could not be confirmed. */
    synchronized boolean end() {
        if (!isOurs) leave("the call was not answered by the app");
        long begun = SystemClock.elapsedRealtime();
        long sentAt = 0;
        for (int sent = 0; settled.getCount() > 0; ) {
            int standing = standing();
            long now = SystemClock.elapsedRealtime();
            switch (Core.endStep(standing, sent, now - sentAt, now - begun)) {
                case SEND -> {
                    report.accept("hanging up, attempt " + ++sent);
                    sentAt = now;
                    // The key does nothing to calls of other apps. Our app has told Android to end this one, which gets six seconds.
                    if (app != null && sent < 3) continue;
                    if (app != null && Core.isOnlyCall(PhoneCalls.list(), id) != 1) {
                        report.accept("the other app is not stopped, because it may have another call");
                        continue; // the room stays out of this one meanwhile
                    }
                    try {
                        // Ends the other app, which Android starts again when it is needed. Better than a line that stays open. "crash" would
                        // only show a dialog the second time within a minute, and after "force-stop" the app would get no messages any more.
                        Process command = app != null ? start("am", "stop-app", app) : start("input", "keyevent", "KEYCODE_ENDCALL");
                        if (!command.waitFor(COMMAND_WITHIN_MS, TimeUnit.MILLISECONDS)) command.destroy();
                    } catch (IOException | InterruptedException error) {
                        report.accept("the command to hang up failed");
                    }
                }
                case OVER -> settle("line is clear");
                case HAND_OVER -> {
                    handedOver = true;
                    settle("the user has taken over");
                }
                case GIVE_UP -> {
                    report.accept("WARNING: the end of the call is not confirmed");
                    return false;
                }
                default -> SystemClock.sleep(200);
            }
        }
        return true;
    }

    /** Returns only when nothing is left to do. Harmless to other calls, however long it takes. */
    void endForCertain() {
        while (!end()) SystemClock.sleep(TRY_AGAIN_AFTER_MS);
    }

    /** The user goes on with it, so it must not be ended any more. */
    synchronized void leave(String why) {
        if (settled.getCount() == 0) return;
        handedOver = true;
        settle(why);
    }

    private void settle(String result) {
        if (muted) audio.setMicrophoneMute(mutedBefore);
        muted = false;
        if (sound != null) sound.close();
        report.accept(result);
        settled.countDown();
    }

    private static Process start(String... command) throws IOException {
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(new File("/dev/null")).start();
    }
}
