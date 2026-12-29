package dev.aiphonecaller;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/** Deletes old calls once a day, also when nobody opens the app. */
public final class PurgeJob extends JobService {
    private static final int ID = 1;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    static void schedule(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(ID) != null) return;
        scheduler.schedule(new JobInfo.Builder(ID, new ComponentName(context, PurgeJob.class)).setPeriodic(DAY_MS).setPersisted(true).build());
    }

    @Override
    public boolean onStartJob(JobParameters parameters) {
        new Thread(() -> {
            new PastCalls(this).purge();
            new RingLog(this).purge();
            jobFinished(parameters, false);
        }, "purge").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters parameters) {
        return false;
    }
}
