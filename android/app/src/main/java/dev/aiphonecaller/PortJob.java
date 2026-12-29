package dev.aiphonecaller;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.PersistableBundle;
import android.util.Log;

import java.io.IOException;

/** After a restart of the phone: opens the port of the debugging service again as soon as there is a Wi-Fi, so that the AI can have calls. See {@link Debugging}.
 *  {@link PortOpener} does the same sooner, as long as the app is running. */
public final class PortJob extends JobService {
    private static final int ID = 3;
    private static final String TRY = "try";
    /** After the last one the user is told, and it goes on at that pace. */
    private static final long[] WAIT_MS = {20_000, 60_000, 5 * 60_000, 30 * 60_000};

    private volatile Thread working;

    /** Whether it is of any use: without a key that the user has allowed it could not sign in. */
    static boolean isNeeded(Context context) {
        return Preferences.debugsOnDemand(context) && Debugging.isAllowed(context) && Preferences.knowsDebuggingKey(context) && !Debugging.hasPort(context);
    }

    /** Plans the work if it is of any use. If only the user can help, they are told, because they may count on the AI answering calls. */
    static void seeToIt(Context context) {
        if (isNeeded(context)) schedule(context);
        else if (HelperLink.state(context) == HelperLink.State.KEY_UNKNOWN) ReadyJob.tell(context);
    }

    /** Begins at once if the app can, and plans it for later as well. Does nothing when both are so already. */
    static void schedule(Context context) {
        PortOpener.start(context);
        if (context.getSystemService(JobScheduler.class).getPendingJob(ID) == null) schedule(context, 0);
    }

    /** There is nothing left to do: it is open, or only the user can help. */
    static void settle(Context context) {
        if (HelperLink.state(context) == HelperLink.State.KEY_UNKNOWN) ReadyJob.tell(context);
        else ReadyJob.clear(context);
    }

    private static void schedule(Context context, int attempt) {
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(TRY, attempt);
        context.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(ID, new ComponentName(context, PortJob.class))
                .setMinimumLatency(WAIT_MS[attempt]).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setExtras(extras).build());
    }

    @Override
    public boolean onStartJob(JobParameters parameters) {
        int attempt = parameters.getExtras().getInt(TRY);
        Thread work = new Thread(() -> {
            try {
                HelperLink.openPort(this, () -> isMine() && isNeeded(this));
            } catch (IOException problem) {
                Log.w(Debugging.TAG, "the port was not opened by the job, try " + attempt);
            } catch (InterruptedException stopped) {
                return; // Android plans it again, and has its answer
            }
            if (!isMine()) return;
            jobFinished(parameters, false);
            if (!isNeeded(this)) {
                settle(this);
                return;
            }
            schedule(this, Math.min(attempt + 1, WAIT_MS.length - 1));
            if (attempt == WAIT_MS.length - 2) ReadyJob.tell(this);
        }, "open-port");
        working = work;
        work.start();
        return true;
    }

    /** Whether the work of this thread is still wanted. */
    private boolean isMine() {
        return working == Thread.currentThread();
    }

    @Override
    public boolean onStopJob(JobParameters parameters) {
        Thread work = working;
        working = null;
        if (work != null) work.interrupt(); // it puts the settings back before it ends
        return true;
    }
}
