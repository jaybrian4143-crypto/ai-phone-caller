package dev.aiphonecaller;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.service.notification.StatusBarNotification;

import dev.aiphonecaller.core.AssistantDesk;

import java.util.List;

/** Tells the user that an assistant would like to have a call placed, or the opening changed. Allowing it needs the screen behind it. */
final class ErrandNotice {
    private static final String CHANNEL = "errands";
    /** The tag tells the requests apart. */
    private static final int NOTIFICATION = 30;

    private ErrandNotice() {}

    static void show(Context context, AssistantDesk.Errand errand) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.channel_errands), NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(context, 0, ApproveActivity.open(context, errand.id()), PendingIntent.FLAG_IMMUTABLE);
        Notification hidden = new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.errand_hidden)).build();
        manager.notify(errand.id(), NOTIFICATION, new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setColor(context.getColor(R.color.accent)).setContentTitle(ApproveActivity.about(context, errand))
                .setContentText(errand.task()).setStyle(new Notification.BigTextStyle().bigText(errand.task()))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(hidden).setContentIntent(open).setOnlyAlertOnce(true)
                .setTimeoutAfter(Math.max(1, errand.ends() - System.currentTimeMillis())).build());
    }

    /** Takes back what has been decided or is over. */
    static void clean(Context context, List<AssistantDesk.Errand> waiting) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        for (StatusBarNotification one : manager.getActiveNotifications()) {
            if (one.getId() == NOTIFICATION && waiting.stream().noneMatch(errand -> errand.id().equals(one.getTag()))) manager.cancel(one.getTag(), NOTIFICATION);
        }
    }
}
