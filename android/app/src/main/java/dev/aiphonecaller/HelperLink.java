package dev.aiphonecaller;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import dev.aiphonecaller.helper.CallHelper;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;

import rikka.shizuku.Shizuku;

/**
 * The app's single connection to the helper process, shared by the screen and the call service. Whoever needs the helper borrows it
 * with {@link #ask}. Usually it is there all the time, as long as the user keeps debugging and Shizuku running. If debugging is to be
 * on only when it is needed (see {@link Debugging}), the first one to borrow the helper has everything started, and the last one to
 * give it back has everything ended.
 */
final class HelperLink {
    /** ON_DEMAND: not there, but it can be started at any time. LEFT_ON: the same, but the user has debugging on just now.
     *  PORT_CLOSED: it needs a Wi-Fi first. KEY_UNKNOWN: the user has to allow the key of the app again. */
    enum State {
        WAITING_FOR_SHIZUKU, ASKING, DENIED, CONNECTING, READY, LOST, ON_DEMAND, LEFT_ON, PORT_CLOSED, KEY_UNKNOWN;

        /** Whether the AI can have a call. */
        boolean isReady() {
            return this == READY || this == ON_DEMAND || this == LEFT_ON;
        }
    }

    private static final String TAG = "AiCallHelperLink";
    private static final int REQUEST_SHIZUKU = 1;

    /** The helper watches this object: when the app process ends, it dies. */
    private static final IBinder ALIVE = new Binder();

    private static final Shizuku.UserServiceArgs HELPER =
            new Shizuku.UserServiceArgs(new ComponentName(BuildConfig.APPLICATION_ID, CallHelper.class.getName()))
                    .daemon(true) // see CallHelper
                    .tag("call-helper")
                    .processNameSuffix("helper")
                    .debuggable(BuildConfig.DEBUG)
                    .version(BuildConfig.VERSION_CODE);

    private static volatile State state = State.WAITING_FOR_SHIZUKU;
    private static volatile ICallHelper helper;
    private static boolean started;
    private static volatile int lostInARow;
    private static final Handler LATER = new Handler(Looper.getMainLooper());
    private static final long FIRST_PAUSE_MS = 2_000;
    private static final long LONGEST_PAUSE_MS = 60_000;
    private static final long STARTED_WITHIN_MS = 10_000;
    /** After the starter has done its part. Shizuku and the helper are there after 1 to 2 seconds, as measured. */
    private static final long AGAIN_AFTER_MS = 4_000;
    /** When it is not certain that there will be a Shizuku at all. */
    private static final long AGAIN_IF_UNCERTAIN_MS = 1_500;
    private static final long ENDED_WITHIN_MS = 3_000;
    private static volatile Context app;
    /** Held while the helper is started or ended on demand, which takes seconds. Never on the main thread. */
    private static final Object LENDING = new Object();
    private static volatile int users;
    /** Has been told to finish, and takes on nothing new. */
    private static ICallHelper leaving;
    /** Whether a helper that this run of the app was connected to has ended. Of one from before nothing is known. */
    private static volatile boolean hasSeenItEnd;

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            ICallHelper connected = ICallHelper.Stub.asInterface(binder);
            new Thread(() -> {
                try {
                    connected.attach(ALIVE, Preferences.isDebuggingBorrowed(app));
                    helper = connected;
                    hasSeenItEnd = false;
                    state = State.READY;
                    lostInARow = 0;
                } catch (RemoteException error) {
                    state = State.LOST;
                }
            }, "helper-attach").start();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            helper = null;
            hasSeenItEnd = true;
            state = State.LOST;
            if (!Preferences.debugsOnDemand(app)) reconnectSoon();
            else if (users == 0) new Thread(() -> tidyUp(app), "tidy-up").start(); // it has ended after a call that took longer to end
        }
    };

    /** Tries again by itself while Shizuku is there, with growing pauses in case the helper keeps ending. */
    private static void reconnectSoon() {
        long wait = Math.min(LONGEST_PAUSE_MS, FIRST_PAUSE_MS << Math.min(lostInARow++, 10));
        LATER.postDelayed(() -> {
            if (state == State.LOST) connect();
        }, wait);
    }

    private HelperLink() {}

    static State state(Context context) {
        State now = state;
        boolean isHere = now == State.READY;
        if (!Preferences.debugsOnDemand(context) || users > 0 && (isHere || now == State.CONNECTING)) return now;
        if (!isHere) {
            if (!Debugging.isAllowed(context) || !Preferences.knowsDebuggingKey(context)) return State.KEY_UNKNOWN;
            if (!Debugging.hasPort(context)) return State.PORT_CLOSED;
        }
        return isLeftOn(context) ? State.LEFT_ON : State.ON_DEMAND;
    }

    /** Whether the user has debugging on although it is to be on only when it is needed. Independent of whether the AI could have a call. */
    static boolean isLeftOn(Context context) {
        return Preferences.debugsOnDemand(context) && users == 0 && Debugging.isLeftOn(context);
    }

    /** The helper for as long as somebody needs it. Has to be closed, after the last call of theirs is over. */
    static final class Loan implements AutoCloseable {
        private final Context context;
        private final FutureTask<ICallHelper> fetching = new FutureTask<>(this::fetchUnlessBack);
        private volatile boolean isBack;

        private Loan(Context context) {
            this.context = context;
        }

        private ICallHelper fetchUnlessBack() throws IOException, InterruptedException {
            if (!Preferences.debugsOnDemand(context)) return helper;
            synchronized (LENDING) {
                if (isBack) throw new IOException(context.getString(R.string.helper_lost)); // nobody would switch debugging off again
                return fetch(context);
            }
        }

        /** Waits until the helper is there. Null when Shizuku has to be started by the user. */
        ICallHelper get() throws IOException, InterruptedException {
            try {
                return fetching.get();
            } catch (ExecutionException problem) {
                if (problem.getCause() instanceof IOException expected) throw new IOException(expected.getMessage());
                throw new IOException(context.getString(R.string.helper_lost));
            }
        }

        /** Takes some seconds when this was the last one. Not for the main thread. */
        @Override
        public synchronized void close() {
            if (isBack) return;
            isBack = true;
            giveBack(context);
        }
    }

    /** Returns at once; the helper is being fetched in the meantime. */
    static Loan ask(Context context) {
        Context app = context.getApplicationContext();
        synchronized (HelperLink.class) {
            ++users;
        }
        Loan loan = new Loan(app);
        if (Preferences.debugsOnDemand(app)) new Thread(loan.fetching, "fetch-helper").start();
        else loan.fetching.run();
        return loan;
    }

    private static ICallHelper fetch(Context app) throws IOException, InterruptedException {
        ICallHelper known = helper;
        long begun = SystemClock.elapsedRealtime();
        if (known != null && known.asBinder().isBinderAlive()) {
            if (known != leaving) return known;
            // It is still seeing to it that the call before is over. After that it switches debugging off, so everything begins anew.
            while (known.asBinder().isBinderAlive()) {
                if (SystemClock.elapsedRealtime() - begun > STARTED_WITHIN_MS) throw new IOException(app.getString(R.string.demand_in_use));
                Thread.sleep(20);
            }
            begun = SystemClock.elapsedRealtime();
        }
        if (!Debugging.isAllowed(app)) throw new IOException(app.getString(R.string.debugging_not_allowed));
        start(app);
        Debugging.on(app);
        long end = begun + STARTED_WITHIN_MS;
        boolean isOnItsWay = Shizuku.pingBinder() || Debugging.startShizuku(app, end);
        for (long again = SystemClock.elapsedRealtime() + (isOnItsWay ? AGAIN_AFTER_MS : AGAIN_IF_UNCERTAIN_MS); ; Thread.sleep(20)) {
            known = helper; // looked at before the time, which a second start may have used up
            if (known != null && known.asBinder().isBinderAlive()) {
                Log.i(TAG, "started on demand after " + (SystemClock.elapsedRealtime() - begun) + " ms");
                return known;
            }
            long now = SystemClock.elapsedRealtime();
            if (now >= end) break;
            if (now < again || Shizuku.pingBinder() || !Debugging.canStartBefore(end)) continue;
            again = end; // only this once; a call may be waiting
            Log.w(TAG, "Shizuku has not come, so once more");
            try {
                Debugging.startShizuku(app, end);
            } catch (IOException problem) {
                Log.w(TAG, "that did not work either"); // the first one may still come
            }
        }
        Log.w(TAG, "not started on demand, state " + state);
        throw new IOException(app.getString(state == State.DENIED || state == State.ASKING ? R.string.shizuku_denied_text : R.string.shizuku_not_started));
    }

    private static void giveBack(Context app) {
        synchronized (LENDING) { // waits for whoever is still fetching
            synchronized (HelperLink.class) {
                if (--users > 0) return;
            }
            if (Preferences.debugsOnDemand(app) && Preferences.isDebuggingBorrowed(app)) end(app);
        }
    }

    /**
     * Ends the helper and then debugging. If the helper still has a call to end, it goes on doing that, and switches debugging off by
     * itself afterwards.
     */
    private static void end(Context app) {
        ICallHelper last = helper;
        if (last != null) {
            try {
                leaving = last;
                last.finish();
                for (long end = SystemClock.elapsedRealtime() + ENDED_WITHIN_MS; last.asBinder().isBinderAlive() && SystemClock.elapsedRealtime() < end; ) SystemClock.sleep(20);
            } catch (RemoteException gone) {
                // That is what was wanted.
            }
            if (last.asBinder().isBinderAlive()) {
                Log.w(TAG, "the helper is still busy, so debugging stays on");
                return;
            }
        }
        helper = null;
        if (Preferences.debugsOnDemand(app)) state = State.WAITING_FOR_SHIZUKU; // see state()
        Debugging.off(app);
        // Shizuku ends with that. Whoever comes next must not take the old one for a new one.
        for (long end = SystemClock.elapsedRealtime() + ENDED_WITHIN_MS; Shizuku.pingBinder() && SystemClock.elapsedRealtime() < end; ) SystemClock.sleep(20);
    }

    /** Whether switching debugging off now could cut something short: a call, or the end of one that the helper is still seeing to. */
    private static boolean isInUse() {
        ICallHelper last = helper;
        return users > 0 || last != null && last == leaving && last.asBinder().isBinderAlive();
    }

    /** Signs in to the debugging service, see {@link Debugging#meet}. */
    static boolean meetDebugging(Context context, int askUserMs) throws IOException, InterruptedException {
        synchronized (LENDING) {
            if (isInUse()) throw new IOException(context.getString(R.string.demand_in_use));
            return Debugging.meet(context.getApplicationContext(), askUserMs);
        }
    }

    /** Opens the port of the debugging service, which ends Shizuku. False when the helper is in use.
     *  @param isWanted asked when it is its turn, because the user may have changed their mind while it was waiting */
    static boolean openPort(Context context, BooleanSupplier isWanted) throws IOException, InterruptedException {
        synchronized (LENDING) {
            if (isInUse() || !isWanted.getAsBoolean()) return false;
            Debugging.openPort(context.getApplicationContext());
            return true;
        }
    }

    /** Switches debugging off if it was left on, but not while the helper may still be ending a call. */
    static void tidyUp(Context app) {
        synchronized (LENDING) {
            Debugging.wirelessOff(app); // whoever opens the port does so under the same lock, so nobody is
            if (users > 0 || !Preferences.isDebuggingBorrowed(app) || Debugging.isOffAlready(app)) return;
            ICallHelper last = helper;
            boolean isHere = last != null && last.asBinder().isBinderAlive();
            if (!isHere && (hasSeenItEnd || Debugging.isForgotten(app))) Debugging.off(app);
        }
    }

    /** From now on debugging is on only when it is needed, or the other way round. Not for the main thread.
     *  @return false when the helper is in use */
    static boolean onDemand(Context context, boolean wanted) throws IOException {
        Context app = context.getApplicationContext();
        synchronized (LENDING) {
            if (isInUse()) return false;
            end(app);
            if (isInUse()) return false; // it could not end yet
            boolean before = Preferences.debugsOnDemand(app);
            Preferences.debugsOnDemand(app, wanted); // first, so that nobody tries to bring Shizuku back
            if (wanted && !Debugging.allOff(app)) {
                Preferences.debugsOnDemand(app, before);
                throw new IOException(app.getString(R.string.debugging_not_off));
            }
            state = State.WAITING_FOR_SHIZUKU;
            return true;
        }
    }

    /** For work without the screen, where nobody would see that Shizuku has ended before the app was started. */
    static void startUnseen(Context context) {
        start(context);
        if (!Preferences.debugsOnDemand(context) && !Shizuku.pingBinder()) ReadyJob.lookUnlessPlanned(context);
    }

    /** Safe to call whenever the screen opens. */
    static synchronized void start(Context context) {
        if (!started) {
            started = true;
            app = context.getApplicationContext();
            new Thread(() -> tidyUp(app), "tidy-up").start(); // an earlier run may have ended in the middle of something
            Shizuku.addRequestPermissionResultListener((requestCode, result) -> connect());
            Shizuku.addBinderDeadListener(() -> {
                if (helper == null) state = State.WAITING_FOR_SHIZUKU;
                if (!Preferences.debugsOnDemand(app)) ReadyJob.lookSoon(app); // the user may be out of the house by now and count on the AI
            });
            Shizuku.addBinderReceivedListenerSticky(() -> {
                ReadyJob.clear(app);
                connect();
            });
        } else if (state == State.LOST || state == State.DENIED) {
            connect();
        }
        if (PortJob.isNeeded(context)) PortJob.schedule(context);
    }

    private static void connect() {
        if (!Shizuku.pingBinder()) {
            state = State.WAITING_FOR_SHIZUKU;
        } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            ICallHelper known = helper;
            if (known != null && known.asBinder().isBinderAlive()) return; // it may be in a call
            state = State.CONNECTING;
            Shizuku.bindUserService(HELPER, CONNECTION);
        } else if (Shizuku.shouldShowRequestPermissionRationale()) {
            state = State.DENIED;
        } else {
            state = State.ASKING;
            Shizuku.requestPermission(REQUEST_SHIZUKU);
        }
    }
}
