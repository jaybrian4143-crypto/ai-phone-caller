package dev.aiphonecaller;

import android.telecom.Call;
import android.telecom.VideoProfile;
import android.util.Log;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Waits for the one call that the user places in another app for the AI. Only the first voice call that is placed there from now on
 * counts, once. Everything else that happens in that app is none of our business. Only the screen of this app begins this,
 * never an assistant.
 */
final class Handover {
    private static final String TAG = "AiRing";
    private static final long LOOK_EVERY_MS = 200;
    private static Handover waiting;

    private final String app;
    private final long since = System.currentTimeMillis();
    private final BlockingQueue<Call> placed = new ArrayBlockingQueue<>(1);

    private Handover(String app) {
        this.app = app;
    }

    static synchronized Handover begin(String app) {
        waiting = new Handover(app);
        return waiting;
    }

    /** Android tells of a new call that was not there before, or that somebody else has begun. */
    static synchronized void offer(CallWatch watch, Call call) {
        Call.Details about = call.getDetails();
        if (waiting == null || !waiting.app.equals(Ring.makerOf(about))) return;
        boolean isMeant = about.getCallDirection() == Call.Details.DIRECTION_OUTGOING && about.getCreationTimeMillis() >= waiting.since
                && !VideoProfile.isVideo(about.getVideoState()) && watch.isAlone(call);
        // No name in here. The numbers are those of android.telecom.Call.
        Log.i(TAG, "a call in the other app, direction " + about.getCallDirection() + ", state " + about.getState() + ", video " + about.getVideoState()
                + ", for the AI " + isMeant);
        if (!isMeant) return;
        waiting.placed.add(call);
        waiting = null;
    }

    /** Null when the user has not placed one in that time, or when there is no reason to go on waiting. */
    Call await(BooleanSupplier goOn, long longestMs) throws InterruptedException {
        for (long end = System.nanoTime() + longestMs * 1_000_000; goOn.getAsBoolean() && System.nanoTime() < end; ) {
            Call call = placed.poll(LOOK_EVERY_MS, TimeUnit.MILLISECONDS);
            if (call != null) return call;
        }
        return null;
    }

    /** From here on every call belongs to the user again. */
    void stop() {
        synchronized (Handover.class) {
            if (waiting == this) waiting = null;
        }
    }
}
