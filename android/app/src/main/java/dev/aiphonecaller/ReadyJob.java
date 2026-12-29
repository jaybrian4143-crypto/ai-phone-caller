package dev.aiphonecaller;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.PersistableBundle;

import rikka.shizuku.Shizuku;

/**
 * Tells the user when Shizuku is not running. After a restart of the phone it looks whether it has come back. Shizuku tries to start by itself only
 * once and for three seconds, which is too early when the Wi-Fi is not connected yet. So this waits
 * a little, and tells the user only if it is really needed.
 */
public final class ReadyJob extends JobService {
    private static final int ID = 2;
    private static final String CHANNEL = "ready";
    private static final int NOTIFICATION = 2;
    private static final String TRY = "try";
    /** Shizuku usually takes a few seconds, and somebody may start it by hand. */
    private static final long[] WAIT_MS = {60_000, 2 * 60_000};
    private static final long SOON_MS = 15_000;

    static void schedule(Context context, int attempt) {
        schedule(context, attempt, WAIT_MS[attempt]);
    }

    private static void schedule(Context context, int attempt, long wait) {
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(TRY, attempt);
        context.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(ID, new ComponentName(context, ReadyJob.class))
                .setMinimumLatency(wait).setOverrideDeadline(wait * 2).setExtras(extras).build());
    }

    /** Shizuku has just ended, for example because the Wi-Fi is gone. Tells the user unless it is back in a moment. */
    static void lookSoon(Context context) {
        schedule(context, WAIT_MS.length - 1, SOON_MS);
    }

    /** The same, but after a restart of the phone Shizuku gets the longer time that is planned for it. */
    static void lookUnlessPlanned(Context context) {
        if (context.getSystemService(JobScheduler.class).getPendingJob(ID) == null) lookSoon(context);
    }

    /** Takes the message back once everything works. */
    static void clear(Context context) {
        context.getSystemService(NotificationManager.class).cancel(NOTIFICATION);
    }

    @Override
    public boolean onStartJob(JobParameters parameters) {
        int attempt = parameters.getExtras().getInt(TRY);
        if (Preferences.debugsOnDemand(this)) return false; // then PortJob does that
        if (Shizuku.pingBinder()) { // Shizuku hands its connection over as soon as the app runs
            clear(this);
        } else if (attempt + 1 < WAIT_MS.length) {
            schedule(this, attempt + 1);
        } else {
            tell(this);
        }
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters parameters) {
        return true;
    }

    static void tell(Context context) {
        boolean isOnDemand = Preferences.debugsOnDemand(context);
        boolean needsKey = isOnDemand && HelperLink.state(context) == HelperLink.State.KEY_UNKNOWN;
        String title = context.getString(needsKey ? R.string.key_unknown : isOnDemand ? R.string.port_closed : R.string.shizuku_off);
        String text = context.getString(needsKey ? R.string.debugging_key_unknown : isOnDemand ? R.string.port_closed_text : R.string.after_restart);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.channel_ready), NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(context, 2, new Intent(context, isOnDemand ? DebuggingActivity.class : SetupActivity.class), PendingIntent.FLAG_IMMUTABLE);
        manager.notify(NOTIFICATION, new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification).setColor(context.getColor(R.color.accent))
                .setContentTitle(title).setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).build());
    }
}
