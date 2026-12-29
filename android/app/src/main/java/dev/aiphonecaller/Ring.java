package dev.aiphonecaller;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telecom.Call;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.util.Log;

import dev.aiphonecaller.core.Core;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One incoming call, from the first ring until somebody answers or it stops. Lives on the main thread,
 * except for what the attendant asks from its own.
 */
final class Ring extends Call.Callback implements Runnable {
    /** Who talks to the caller. The call service, or a stand-in when this is tried out. */
    interface Attendant {
        /** Gets everything ready while it rings, and then calls awaitTurn. False when that is not possible now. */
        boolean prepare(Context context, Ring ring);

        /** Whether it has to do with another call. */
        boolean isBusy(Ring ring);

        /** Whether the helper is there, or can be started. When it has to be, {@link #prepare} does that. */
        boolean hasHelper(Context context);
    }

    static Attendant attendant = CallService.ATTENDANT;

    private static final String TAG = "AiRing";
    private static final long ANSWERED_WITHIN_MS = 5_000;
    private static final long LOOK_EVERY_MS = 250;
    /** The part of Android that makes the calls of the SIM card. No other app can have this name. In the preview it is the line inside the phone. */
    static String phone = BuildConfig.DEBUG ? BuildConfig.APPLICATION_ID : "com.android.phone";

    // Results of Core.ringStep. The remaining ones say why the AI leaves the call alone.
    static final int WAIT = 0;
    static final int WARM_UP = 1;
    static final int ANSWER = 2;
    static final int NOT_A_PHONE_CALL = 3;
    static final int EMERGENCY = 4;
    static final int NEVER_ANSWER = 5;
    static final int OTHER_CALL = 6;
    static final int APP_BUSY = 7;

    // The facts that it decides on.
    private static final int IS_PHONE_CALL = 1;
    private static final int IS_ONLY_CALL = 2;
    private static final int IS_EMERGENCY = 4;
    private static final int IS_EXCLUDED = 8;
    private static final int IS_APP_BUSY = 16;
    private static final int IS_READY = 32;

    private final CallWatch watch;
    private final Call call;
    private final Answering wanted;
    private String number = ""; // empty as long as the caller does not show it
    private final long time = System.currentTimeMillis();
    private final long since = SystemClock.elapsedRealtime();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int step = WAIT;
    private long answerAtMs = -1;
    private boolean notReady;
    private long rangMs = -1; // known once it has stopped ringing
    private boolean over;
    private boolean isPrepared;
    // Shared with the thread of the attendant.
    private volatile boolean isAttendantReady;
    private volatile boolean isMyTurn;
    private volatile boolean isAnsweredByAi;
    private volatile boolean isActive;
    private volatile boolean isGivenUp;
    private final CountDownLatch decided = new CountDownLatch(1);
    private final CountDownLatch answered = new CountDownLatch(1);

    /** Does nothing unless the user has turned it on, and leaves the calls of other apps out unless the user wants them answered. */
    static void watch(CallWatch watch, Call call) {
        String maker = makerOf(call.getDetails());
        boolean isOfApp = maker != null && !maker.equals(phone);
        try {
            Answering wanted = Answering.load(watch);
            if (isOfApp && !wanted.apps().contains(maker)) return;
            if (!wanted.isOn()) {
                new Thread(() -> Answering.giveBackControl(watch), "give-back").start();
                return;
            }
            HelperLink.startUnseen(watch);
            Ring ring = new Ring(watch, call, wanted);
            call.registerCallback(ring, ring.handler);
            ring.run();
        } catch (IOException unreadable) {
            Log.w(TAG, "the settings cannot be read, so the phone just rings");
        }
    }

    private Ring(CallWatch watch, Call call, Answering wanted) {
        this.watch = watch;
        this.call = call;
        this.wanted = wanted;
    }

    String id() {
        return call.getDetails().getId();
    }

    /** Empty when the caller does not show it, and always for a call of another app. */
    String number() {
        return number;
    }

    /** The package of the other app that this call belongs to, or null for a call of the SIM card. */
    String app() {
        String maker = makerOf(call.getDetails());
        return maker == null || maker.equals(phone) ? null : maker;
    }

    String callerName() {
        return nameIn(call.getDetails());
    }

    /** What the other app calls the other party, who may have chosen that name themself. Empty when it does not tell. */
    static String nameIn(Call.Details about) {
        String name = about.getCallerDisplayName();
        if (name == null || name.isBlank()) name = about.getContactDisplayName();
        return name == null ? "" : OtherApp.clean(name);
    }

    Answering wanted() {
        return wanted;
    }

    /** For the thread of the attendant, when everything is ready: waits until the AI may answer. False when it must not any more. */
    boolean awaitTurn() throws InterruptedException {
        isAttendantReady = true;
        decided.await();
        return isMyTurn;
    }

    /** For the thread of the attendant, on its turn. Returns whether the call is answered, and by the AI. */
    boolean answer() throws InterruptedException {
        handler.post(() -> {
            readNumber(call.getDetails());
            // The user was faster, another call has come in, or what is known about this one has changed since the decision.
            if (rangMs >= 0 || !watch.isAlone(call) || isVideo() || isExcluded()) {
                answered.countDown();
                return;
            }
            isAnsweredByAi = true;
            call.answer(VideoProfile.STATE_AUDIO_ONLY);
        });
        if (answered.await(ANSWERED_WITHIN_MS, TimeUnit.MILLISECONDS) && isActive && isAnsweredByAi) return true;
        isGivenUp = true;
        handler.post(this::hangUpIfNobodyIsThere);
        return false;
    }

    /** The answer has taken effect after all, but too late for the AI. */
    private void hangUpIfNobodyIsThere() {
        if (isGivenUp && isAnsweredByAi && isActive) call.disconnect();
    }

    /** Whether it is a video call of another app. The camera is nothing for the AI, so such a call just rings. */
    boolean isVideo() {
        return app() != null && VideoProfile.isVideo(call.getDetails().getVideoState());
    }

    private boolean isExcluded() {
        return !number.isEmpty() && wanted.isExcluded(number);
    }

    /** The package that handles the call, or null when Android does not tell. */
    static String makerOf(Call.Details about) {
        PhoneAccountHandle account = about.getAccountHandle();
        return account == null ? null : account.getComponentName().getPackageName();
    }

    /** Looked up again and again, because it can come later than the call, and disappear with it. */
    private void readNumber(Call.Details about) {
        if (app() != null) return; // what an app puts there is not a number that anybody has checked
        Uri handle = about.getHandle();
        boolean shown = about.getHandlePresentation() == TelecomManager.PRESENTATION_ALLOWED;
        if (shown && handle != null && "tel".equals(handle.getScheme())) number = People.digits(handle.getSchemeSpecificPart());
    }

    /** One look at everything that matters. */
    @Override
    public void run() {
        if (rangMs >= 0) return;
        long ringing = SystemClock.elapsedRealtime() - since;
        long waitMs = wanted.isForAll() ? 0 : wanted.waitSeconds() * 1000L;
        step = Core.ringStep(facts(), ringing, waitMs);
        if (step == WARM_UP && wanted.isLive() && !isPrepared) isPrepared = attendant.prepare(watch, this);
        if (step == ANSWER) {
            answerAtMs = ringing;
            isMyTurn = wanted.isLive();
        }
        notReady = step == WARM_UP && ringing >= waitMs;
        if (step == WAIT || step == WARM_UP) handler.postDelayed(this, LOOK_EVERY_MS);
        else decided.countDown();
    }

    private int facts() {
        Call.Details about = call.getDetails();
        readNumber(about);
        String app = app();
        boolean isPhoneCall = app == null ? phone.equals(makerOf(about)) : wanted.apps().contains(app);
        boolean isEmergency = about.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL)
                || about.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE);
        return (isPhoneCall && !isVideo() ? IS_PHONE_CALL : 0)
                | (watch.isAlone(call) ? IS_ONLY_CALL : 0)
                | (isEmergency ? IS_EMERGENCY : 0)
                | (isExcluded() ? IS_EXCLUDED : 0)
                | (attendant.isBusy(this) ? IS_APP_BUSY : 0)
                | (attendant.hasHelper(watch) && (isAttendantReady || !wanted.isLive()) ? IS_READY : 0);
    }

    @Override
    public void onStateChanged(Call changed, int state) {
        if (state == Call.STATE_RINGING) return;
        if (state == Call.STATE_ACTIVE) isActive = true;
        stopLooking();
        hangUpIfNobodyIsThere();
        // While it is only ending, the reason is not known yet.
        if (state == Call.STATE_ACTIVE || state == Call.STATE_DISCONNECTED) finish(state);
    }

    @Override
    public void onDetailsChanged(Call changed, Call.Details about) {
        readNumber(about);
    }

    @Override
    public void onCallDestroyed(Call gone) {
        finish(Call.STATE_DISCONNECTED);
    }

    private void stopLooking() {
        handler.removeCallbacks(this);
        if (rangMs < 0) rangMs = SystemClock.elapsedRealtime() - since;
        decided.countDown();
        answered.countDown();
    }

    private void finish(int state) {
        if (over) return;
        over = true;
        stopLooking();
        call.unregisterCallback(this);
        DisconnectCause cause = call.getDetails().getDisconnectCause();
        RingLog.End end = switch (state) {
            case Call.STATE_ACTIVE -> isAnsweredByAi ? RingLog.End.AI : RingLog.End.TAKEN;
            case Call.STATE_DISCONNECTED -> switch (cause == null ? DisconnectCause.UNKNOWN : cause.getCode()) {
                case DisconnectCause.REJECTED, DisconnectCause.LOCAL -> RingLog.End.DECLINED;
                case DisconnectCause.MISSED, DisconnectCause.REMOTE, DisconnectCause.CANCELED -> RingLog.End.MISSED;
                default -> RingLog.End.UNCLEAR;
            };
            default -> RingLog.End.UNCLEAR;
        };
        Log.i(TAG, "rang " + rangMs / 1000 + " s, end " + end + ", step " + step); // no number in here
        RingLog.Entry entry = new RingLog.Entry(time, number, rangMs, end, step, answerAtMs, notReady);
        new Thread(() -> {
            try {
                new RingLog(watch).add(entry);
            } catch (IOException error) {
                Log.w(TAG, "not stored");
            }
        }, "ring-log").start();
    }
}
