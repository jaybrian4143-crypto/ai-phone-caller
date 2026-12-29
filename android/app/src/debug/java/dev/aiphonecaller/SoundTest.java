package dev.aiphonecaller;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Bundle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Behaves like the call of a messenger, without one: plays a quiet tone as speech of a call, listens to the microphone as
 * calls do, and writes down how much of another tone it hears there. See sound-test.sh.
 */
public final class SoundTest extends Activity {
    static final int RATE = 48_000;
    /** What this app plays, as if it were the other party. */
    public static final int THEIRS = 500;
    /** What the helper puts in place of the microphone, as if it were the AI. */
    public static final int OURS = 1_200;
    public static final int THEIR_HEIGHT = 800;
    /** What this app plays besides, as if it were a video. It is nothing for the helper. */
    public static final int VIDEO = 900;
    /** So many signs of the tone of the video in a whole call mean that it is heard, see {@link #videoIn}. */
    public static final int IS_VIDEO = 6;
    private static final int SECONDS = 9;
    /** Whether to play the call aloud from now on, in spite of the helper. */
    static volatile boolean aloud;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        boolean inCall = getIntent().getBooleanExtra("call", false);
        aloud = false;
        new Thread(() -> {
            String result;
            try {
                result = run(inCall);
            } catch (RuntimeException error) {
                result = "failed: " + error;
            }
            write("sound.txt", result);
            finish();
        }, "sound").start();
    }

    private void write(String file, String text) {
        try {
            Files.write(getFilesDir().toPath().resolve(file), text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @SuppressWarnings("MissingPermission")
    private String run(boolean inCall) {
        AudioManager audio = getSystemService(AudioManager.class);
        int before = audio.getMode();
        if (inCall) audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
        AudioTrack track = voice();
        AudioTrack idle = voice(); // never plays, which is no reason to end the call
        AudioTrack video = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .build();
        AudioRecord record = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .build();
        try {
            track.play();
            video.play();
            record.startRecording();
            short[] tone = tone(THEIRS, THEIR_HEIGHT, RATE / 50, RATE);
            short[] other = tone(VIDEO, THEIR_HEIGHT, RATE / 50, RATE);
            short[] heard = new short[RATE / 50];
            StringBuilder result = new StringBuilder();
            boolean isWritten = false;
            for (int second = 0; second < SECONDS; ++second) {
                double ours = 0;
                for (int i = 0; i < 50; ++i) {
                    track.write(tone, 0, tone.length);
                    video.write(other, 0, other.length);
                    record.read(heard, 0, heard.length);
                    ours += strength(heard, OURS, RATE) / 50;
                    if (aloud && track.getPreferredDevice() == null) track.setPreferredDevice(speaker(audio)); // stronger than the policy of the helper
                    if (aloud && !isWritten && type(track.getRoutedDevice()).equals("2")) {
                        write("aloud.txt", "app: the call really came out of the speaker"); // at once, because the helper stops this app
                        isWritten = true;
                    }
                }
                result.append(String.format(Locale.ROOT, "app: second %d, tone of the helper in the microphone %.0f, plays on %s, a video on %s, records from %s%n", second, ours,
                        type(track.getRoutedDevice()), type(video.getRoutedDevice()), type(record.getRoutedDevice())));
            }
            return result.toString();
        } finally {
            track.release();
            idle.release();
            video.release();
            record.release();
            if (inCall) audio.setMode(before);
        }
    }

    private static AudioTrack voice() {
        return new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .build();
    }

    private static AudioDeviceInfo speaker(AudioManager audio) {
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return device;
        }
        return null;
    }

    /** 25 is the helper; 1 and 2 are the earpiece and the speaker, 15 is the microphone. */
    private static String type(AudioDeviceInfo device) {
        return device == null ? "nothing" : String.valueOf(device.getType());
    }

    /** A whole number of periods, so that the pieces fit together. */
    public static short[] tone(int frequency, int height, int samples, int rate) {
        short[] tone = new short[samples];
        for (int i = 0; i < samples; ++i) tone[i] = (short) (height * Math.sin(2 * Math.PI * frequency * i / rate));
        return tone;
    }

    /** The height of the tone of this frequency in the samples (Goertzel). */
    public static double strength(short[] samples, int frequency, int rate) {
        double turn = 2 * Math.cos(2 * Math.PI * frequency / rate);
        double a = 0;
        double b = 0;
        for (short sample : samples) {
            double next = sample + turn * a - b;
            b = a;
            a = next;
        }
        return Math.sqrt(Math.max(0, a * a + b * b - turn * a * b)) * 2 / samples.length;
    }

    /**
     * The signs of the tone of the video in a frame of 20 ms. A little of it is one sign only, because a gap in another tone has every frequency
     * for one or two frames. So much as no gap can make is enough by itself.
     */
    public static int videoIn(short[] frame) {
        double strength = strength(frame, VIDEO, 24_000);
        return strength > THEIR_HEIGHT / 2.0 ? IS_VIDEO : strength > 5 ? 1 : 0;
    }

    public static double loudness(short[] samples) {
        double sum = 0;
        for (short sample : samples) sum += sample * sample;
        return Math.sqrt(sum / samples.length);
    }
}
