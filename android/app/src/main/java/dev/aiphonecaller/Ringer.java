package dev.aiphonecaller;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** Calls the user to the phone while the AI talks to somebody who needs them urgently. */
final class Ringer {
    private static final long[] PATTERN = {0, 800, 600};

    private final Vibrator vibrator;
    private Ringtone ringtone;

    /** @param mayBreakSilence whether it is heard although the phone is silent or must not be disturbed */
    Ringer(Context context, boolean mayBreakSilence) {
        vibrator = context.getSystemService(Vibrator.class);
        // Vibrates in any case: the usual kind would be left out on a silent phone.
        vibrator.vibrate(VibrationEffect.createWaveform(PATTERN, 0), VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM));
        boolean isSilent = isSilent(context);
        if (isSilent && !mayBreakSilence) return;
        Uri sound = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE);
        ringtone = sound == null ? null : RingtoneManager.getRingtone(context, sound);
        if (ringtone == null) return;
        ringtone.setAudioAttributes(new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(isSilent ? AudioAttributes.USAGE_ALARM : AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        ringtone.setLooping(true);
        ringtone.play();
    }

    static boolean isSilent(Context context) {
        return context.getSystemService(AudioManager.class).getRingerMode() != AudioManager.RINGER_MODE_NORMAL
                || context.getSystemService(NotificationManager.class).getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL;
    }

    void stop() {
        vibrator.cancel();
        if (ringtone != null) ringtone.stop();
        ringtone = null;
    }
}
