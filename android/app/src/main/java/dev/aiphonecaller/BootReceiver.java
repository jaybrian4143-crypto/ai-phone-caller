package dev.aiphonecaller;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** After a restart of the phone or an update of the app: has a look later whether the AI can make calls again, and
 *  makes the phone reachable for the assistants if the user wants that. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        PurgeJob.schedule(context);
        if (Preferences.assistants(context)) Assistants.apply(context);
        boolean isOnDemand = Preferences.debugsOnDemand(context);
        if (isOnDemand) PortJob.seeToIt(context); // an update can need the user as well: 0.50 has a new key
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)) return;
        Log.i(Debugging.TAG, "the phone has started"); // Android tells one app after the other, which can take minutes
        if (!isOnDemand) {
            ReadyJob.schedule(context, 0);
            return;
        }
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                HelperLink.tidyUp(context.getApplicationContext()); // the phone may have restarted during a call
            } finally {
                result.finish();
            }
        }, "tidy-up").start();
    }
}
