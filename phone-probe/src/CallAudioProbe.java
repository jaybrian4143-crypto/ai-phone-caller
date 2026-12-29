import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Locale;

/**
 * Checks on a phone, without root and without installing anything, whether a program with the adb
 * shell identity can hear the other party of a cellular call and speak to them.
 *
 * Run with app_process. "static" only asks for capabilities. "live N" runs for N seconds during a
 * call: it prints the level of the other party each second and plays a one-second beep into the
 * call every three seconds. Nothing is recorded, and the program never places or ends a call.
 */
@SuppressLint({"MissingPermission", "PrivateApi", "DiscouragedPrivateApi"})
public final class CallAudioProbe {
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int CAPTURE_RATE = 24000; // what the AI service uses
    private static final int BEEP_RATE = 48000;    // stereo, a format the call uplink offers natively

    private static volatile boolean running = true;

    private CallAudioProbe() {}

    /** The audio service checks that the caller's package belongs to its user id, here the shell. */
    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(android.os.Process.SHELL_UID).setPackageName(SHELL_PACKAGE).build();
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }

    public static void main(String[] args) {
        int exitCode = 1;
        try {
            Looper.prepareMainLooper();
            Context context = createContext();
            Constructor<AudioManager> constructor = AudioManager.class.getDeclaredConstructor(Context.class);
            constructor.setAccessible(true);
            AudioManager audio = constructor.newInstance(context);

            boolean ready = checkCapabilities(audio);
            if (args.length == 1 && args[0].equals("static")) {
                exitCode = ready ? 0 : 2;
            } else if (args.length == 2 && args[0].equals("live")) {
                exitCode = runLive(context, audio, Integer.parseInt(args[1])) ? 0 : 3;
            } else {
                System.out.println("usage: static | live <seconds>");
            }
        } catch (Throwable error) {
            print("failure", describe(error));
        }
        System.out.flush();
        // Leaves no audio thread behind.
        Runtime.getRuntime().halt(exitCode);
    }

    private static Context createContext() throws ReflectiveOperationException {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        return new ShellContext((Context) activityThread.getMethod("getSystemContext").invoke(thread));
    }

    private static boolean checkCapabilities(AudioManager audio) {
        print("audio mode", modeName(audio.getMode()));
        try {
            print("call audio interceptable", String.valueOf(AudioManager.class.getMethod("isPstnCallAudioInterceptable").invoke(audio)));
        } catch (ReflectiveOperationException error) {
            print("call audio interceptable", describe(error));
        }
        AudioDeviceInfo output = findTelephony(audio, AudioManager.GET_DEVICES_OUTPUTS);
        AudioDeviceInfo input = findTelephony(audio, AudioManager.GET_DEVICES_INPUTS);
        print("call uplink device", output == null ? "missing" : "present");
        print("call downlink device", input == null ? "missing" : "present");
        return output != null;
    }

    private static boolean runLive(Context context, AudioManager audio, int seconds) throws InterruptedException {
        long waitUntil = System.currentTimeMillis() + 40_000;
        while (audio.getMode() != AudioManager.MODE_IN_CALL) {
            if (System.currentTimeMillis() > waitUntil) {
                print("live test", "no cellular call within 40 s");
                return false;
            }
            Thread.sleep(200);
        }
        print("live test", "call detected, running for " + seconds + " s");

        Thread listener = new Thread(() -> listen(context), "listener");
        Thread beeper = new Thread(() -> beep(context, audio), "beeper");
        listener.start();
        beeper.start();
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end && audio.getMode() == AudioManager.MODE_IN_CALL) {
            Thread.sleep(200);
        }
        print("live test", audio.getMode() == AudioManager.MODE_IN_CALL ? "time is up" : "the call has ended");
        running = false;
        listener.join(2000);
        beeper.join(2000);
        return true;
    }

    /** Prints how loud the other party is, about once per second. */
    private static void listen(Context context) {
        AudioRecord record = null;
        try {
            AudioFormat format = new AudioFormat.Builder().setSampleRate(CAPTURE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            record = new AudioRecord.Builder().setContext(context).setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                    .setAudioFormat(format).setBufferSizeInBytes(CAPTURE_RATE).build();
            record.startRecording();
            AudioDeviceInfo device = record.getRoutedDevice();
            print("listening", record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING
                    ? "started, device type " + (device == null ? "unknown" : device.getType()) : "did not start");

            short[] buffer = new short[CAPTURE_RATE / 50];
            for (int second = 1; running; ++second) {
                int peak = 0;
                int samples = 0;
                while (running && samples < CAPTURE_RATE) {
                    int count = record.read(buffer, 0, buffer.length);
                    if (count <= 0) {
                        print("other party", "read error " + count);
                        return;
                    }
                    for (int i = 0; i < count; ++i) {
                        peak = Math.max(peak, Math.abs(buffer[i]));
                    }
                    samples += count;
                }
                print("other party, second " + second, String.format(Locale.ROOT, "%.1f%%", peak * 100.0 / 32768));
            }
        } catch (Throwable error) {
            print("listening", describe(error));
        } finally {
            if (record != null) {
                record.release();
            }
        }
    }

    /** Speaks into the call: a one-second tone every three seconds. */
    private static void beep(Context context, AudioManager audio) {
        AudioTrack track = null;
        try {
            // The system uses its call uplink only when this device is chosen explicitly.
            AudioDeviceInfo uplink = findTelephony(audio, AudioManager.GET_DEVICES_OUTPUTS);
            AudioFormat format = new AudioFormat.Builder().setSampleRate(BEEP_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
            AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
            track = new AudioTrack.Builder().setContext(context).setAudioAttributes(attributes).setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(BEEP_RATE * 4 / 5).build();
            boolean accepted = track.setPreferredDevice(uplink);
            track.play();

            short[] frames = new short[BEEP_RATE / 50 * 2];
            long position = 0;
            boolean reported = false;
            while (running) {
                for (int i = 0; i < frames.length; i += 2, ++position) {
                    boolean audible = position % (3L * BEEP_RATE) < BEEP_RATE;
                    short sample = audible ? (short) (8000 * Math.sin(2 * Math.PI * 440 * position / BEEP_RATE)) : 0;
                    frames[i] = sample;
                    frames[i + 1] = sample;
                }
                int written = track.write(frames, 0, frames.length);
                if (written < 0) {
                    print("speaking", "write error " + written);
                    return;
                }
                AudioDeviceInfo device = track.getRoutedDevice();
                if (!reported && device != null) {
                    reported = true;
                    boolean intoCall = device.getType() == AudioDeviceInfo.TYPE_TELEPHONY;
                    print("speaking", "device accepted=" + accepted + ", sound goes "
                            + (intoCall ? "into the call" : "to device type " + device.getType() + ", not into the call"));
                    if (!intoCall) {
                        return; // would only make noise on the phone itself
                    }
                }
            }
        } catch (Throwable error) {
            print("speaking", describe(error));
        } finally {
            if (track != null) {
                track.release();
            }
        }
    }

    private static AudioDeviceInfo findTelephony(AudioManager audio, int direction) {
        for (AudioDeviceInfo device : audio.getDevices(direction)) {
            if (device.getType() == AudioDeviceInfo.TYPE_TELEPHONY) {
                return device;
            }
        }
        return null;
    }

    private static String modeName(int mode) {
        switch (mode) {
            case AudioManager.MODE_NORMAL: return "normal (no call)";
            case AudioManager.MODE_RINGTONE: return "ringing";
            case AudioManager.MODE_IN_CALL: return "in a cellular call";
            case AudioManager.MODE_IN_COMMUNICATION: return "in an internet call";
            default: return "other (" + mode + ")";
        }
    }

    private static String describe(Throwable error) {
        Throwable cause = error;
        while (cause instanceof InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }

    private static synchronized void print(String step, String result) {
        System.out.printf(Locale.ROOT, "%-28s %s%n", step, result);
        System.out.flush();
    }
}
