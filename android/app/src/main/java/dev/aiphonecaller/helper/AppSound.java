package dev.aiphonecaller.helper;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Holds the calls of one other app, such as LINE, as long as it is open: what the app plays as the voice of a call comes here and
 * not out of the phone, and whatever it records comes from here and not from the microphone. What else it plays, such as a video, is
 * nothing for the AI and stays where it is. Android has this for car systems (AudioPolicy); it is hidden
 * from apps, but the shell may use it. android/sound-test.sh shows that it works on this phone.
 *
 * The microphone is not turned off meanwhile: the app would notice and stop sending. Nothing of the room gets into the call
 * because the app does not record the microphone at all.
 *
 * Android only leads the app here as long as somebody really listens and plays on this side, and gives it the microphone back
 * after a short gap. So a thread of its own plays without a break from the beginning to {@link #close()}: what the conversation
 * has to say, and silence whenever there is nothing, whether the conversation is over, has not begun or is only late.
 */
@SuppressLint({"PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi", "MissingPermission"})
final class AppSound implements CallSound, AutoCloseable {
    // Constants of AudioMixingRule, AudioMix and AudioAttributes that are hidden as well.
    private static final int MATCH_USAGE = 0x1;
    private static final int MATCH_UID = 0x4;
    private static final int PLAYERS = 0;
    private static final int INJECTOR = 1;
    private static final int LOOP_BACK = 0x2;
    private static final int VIRTUAL_SOURCE = 15;
    private static final int REMOTE_SUBMIX = 8;
    // Constants of AudioPlaybackConfiguration.
    private static final int RELEASED = 0;
    private static final int IDLE = 1;
    private static final int PAUSED = 3;
    private static final int STOPPED = 4;
    private static final int FRAME_MS = 20;
    /** What Android holds ready to be played. All of it is heard later by so much, so it is short. */
    private static final int AHEAD_MS = 80;
    /** How long to wait for words that are late. Less than what is still there to be played. */
    private static final long LATE_BY_MS = 40;
    private static final int MOST_WAITING = 3;
    private static final long READY_WITHIN_MS = 1_000;
    /** Android names no device for a player that is only beginning. After this time it is no longer the beginning. */
    private static final long UNKNOWN_FOR_MS = 1_500;

    private final AudioManager audio;
    private final int uid;
    private final Object theirs;
    private final Object ours;
    private final Object policy;
    private final AudioRecord listener;
    private final AudioTrack speaker;
    /** Runs while the conversation does not listen. */
    private Thread ignoring;
    private final Thread playing = new Thread(this::play, "playing");
    /** What the conversation has to say next. */
    private final BlockingQueue<short[]> words = new ArrayBlockingQueue<>(MOST_WAITING);
    private volatile boolean isOpen = true;
    /** As what the app has played so far. */
    private final Set<Integer> usages = new TreeSet<>();
    /** Since when Android has not said where the call is played, or 0. */
    private long unknownSince;

    /** Throws when the phone does not allow it; then nothing has changed. */
    AppSound(Context shellContext, AudioManager audio, int uid) throws ReflectiveOperationException {
        this.audio = audio;
        this.uid = uid;
        theirs = mix(uid, PLAYERS, AudioFormat.CHANNEL_OUT_STEREO);
        ours = mix(uid, INJECTOR, AudioFormat.CHANNEL_IN_MONO);
        Class<?> builderType = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Class<?> mixType = Class.forName("android.media.audiopolicy.AudioMix");
        Object builder = builderType.getConstructor(Context.class).newInstance(shellContext);
        builderType.getMethod("addMix", mixType).invoke(builder, theirs);
        builderType.getMethod("addMix", mixType).invoke(builder, ours);
        builderType.getMethod("setLooper", Looper.class).invoke(builder, Looper.getMainLooper());
        policy = builderType.getMethod("build").invoke(builder);
        int result = (int) AudioManager.class.getMethod("registerAudioPolicy", policy.getClass()).invoke(audio, policy);
        if (result != 0) throw new IllegalAccessException("the phone does not allow it");
        AudioRecord record = null;
        AudioTrack track = null;
        try {
            AudioRecord.Builder recording = new AudioRecord.Builder().setContext(shellContext)
                    .setAudioFormat(format(CallAudio.LISTEN_RATE, AudioFormat.CHANNEL_IN_MONO)).setBufferSizeInBytes(CallAudio.LISTEN_RATE);
            AudioRecord.Builder.class.getMethod("setAudioAttributes", AudioAttributes.class).invoke(recording, attributes(theirs, REMOTE_SUBMIX));
            record = recording.build();
            record.startRecording();
            // AudioPolicy has methods of its own for this, but they name the wrong package for a process of the shell.
            track = new AudioTrack.Builder().setContext(shellContext).setAudioAttributes(attributes(ours, 0))
                    .setAudioFormat(format(CallAudio.SPEAK_RATE, AudioFormat.CHANNEL_OUT_STEREO)).setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(CallAudio.SPEAK_RATE * 4 * AHEAD_MS / 1000).build();
            track.play();
        } catch (ReflectiveOperationException | RuntimeException error) {
            isOpen = false;
            unregister();
            if (track != null) track.release();
            if (record != null) record.release();
            throw error;
        }
        listener = record;
        speaker = track;
        close(listener);
        playing.start();
        for (long end = SystemClock.elapsedRealtime() + READY_WITHIN_MS; !leadsHere(); SystemClock.sleep(10)) {
            if (playing.isAlive() && SystemClock.elapsedRealtime() < end) continue;
            close();
            throw new IllegalStateException("the sound does not get into the other app");
        }
    }

    /** Whether what is played here goes to where the app records. */
    private boolean leadsHere() {
        AudioDeviceInfo device = speaker.getRoutedDevice();
        return device != null && device.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX;
    }

    private void play() {
        short[] silence = new short[CallAudio.SPEAK_RATE * 2 * FRAME_MS / 1000];
        boolean isTalking = false;
        try {
            while (isOpen) {
                short[] frame = isTalking ? words.poll(LATE_BY_MS, TimeUnit.MILLISECONDS) : words.poll();
                isTalking = frame != null;
                CallSound.write(speaker, isTalking ? frame : silence);
            }
        } catch (IOException | InterruptedException | IllegalStateException closed) {
            // leak notices when this happens too early.
        }
    }

    /** The conversation does not listen any more, or not yet. */
    @Override
    public synchronized void close(AudioRecord unused) {
        if (!isOpen) return;
        ignoring = new Thread(() -> {
            byte[] sound = new byte[CallAudio.LISTEN_RATE / 25];
            while (!Thread.interrupted() && listener.read(sound, 0, sound.length) > 0) { }
        }, "ignoring");
        ignoring.start();
    }

    private static void stop(Thread thread) {
        thread.interrupt();
        try {
            thread.join(1_000);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    /** Whether the app still plays and records here. The call must not be answered, or has to end, when it does not. */
    boolean isHeld() {
        return isOpen && playing.isAlive();
    }

    /** As what the app plays, in numbers of AudioAttributes, whenever there is a new one. 2 is the voice of a call, the only one that comes here. */
    @Override
    public String describe() {
        boolean isNew = false;
        try {
            for (AudioPlaybackConfiguration one : played()) isNew |= usages.add(one.getAudioAttributes().getUsage());
        } catch (ReflectiveOperationException error) {
            return null; // leak ends the call then
        }
        return isNew ? "the other app plays as " + usages : null;
    }

    /** What the app plays right now. Android names all its players to the shell, the idle ones too. One in an unknown state counts as playing. */
    private List<AudioPlaybackConfiguration> played() throws ReflectiveOperationException {
        List<AudioPlaybackConfiguration> theirs = new ArrayList<>();
        for (AudioPlaybackConfiguration one : audio.getActivePlaybackConfigurations()) {
            int state = (int) AudioPlaybackConfiguration.class.getMethod("getPlayerState").invoke(one);
            boolean isSilent = state == RELEASED || state == IDLE || state == PAUSED || state == STOPPED;
            if (!isSilent && (int) AudioPlaybackConfiguration.class.getMethod("getClientUid").invoke(one) == uid) theirs.add(one);
        }
        return theirs;
    }

    /** Null, or how the voice of the call gets out of the phone. An app that asks for a certain device gets it in spite of the policy. */
    private String aloud() throws ReflectiveOperationException {
        boolean isUnknown = false;
        for (AudioPlaybackConfiguration one : played()) {
            if (one.getAudioAttributes().getUsage() != AudioAttributes.USAGE_VOICE_COMMUNICATION) continue;
            AudioDeviceInfo device = one.getAudioDeviceInfo(); // deprecated, but filled in on this phone; sound-test.sh would show if not
            if (device == null) isUnknown = true;
            else if (device.getType() != AudioDeviceInfo.TYPE_REMOTE_SUBMIX) return "the other app plays the call aloud";
        }
        long now = SystemClock.elapsedRealtime();
        if (!isUnknown) unknownSince = 0;
        else if (unknownSince == 0) unknownSince = now;
        return isUnknown && now - unknownSince > UNKNOWN_FOR_MS ? "nobody knows where the other app plays the call" : null;
    }

    @Override
    public synchronized AudioRecord openListener() {
        stop(ignoring);
        return listener;
    }

    @Override
    public Speaker openSpeaker() {
        return new Speaker() {
            @Override
            public void play(short[] frame) throws IOException {
                try {
                    if (!words.offer(frame.clone(), 1, TimeUnit.SECONDS)) throw new IOException("the other app does not take the sound");
                } catch (InterruptedException stopped) {
                    throw new IOException(stopped);
                }
            }

            @Override
            public boolean reachesCall() {
                return isHeld() && leadsHere();
            }

            @Override
            public void close() {
                words.clear();
            }
        };
    }

    /** The app may record nothing but what comes from here, and play the call nowhere else. It could have found a way that Android does not redirect. */
    @Override
    public String leak() {
        String leak;
        try {
            leak = !playing.isAlive() ? "nothing holds the other app any more" : recordsRoom() ? "the other app records the microphone" : aloud();
        } catch (ReflectiveOperationException error) {
            leak = "the phone does not say what the other app plays and records";
        }
        return isOpen ? leak : null; // otherwise given back on purpose, perhaps just now
    }

    private boolean recordsRoom() throws ReflectiveOperationException {
        for (AudioRecordingConfiguration one : audio.getActiveRecordingConfigurations()) {
            int who = (int) AudioRecordingConfiguration.class.getMethod("getClientUid").invoke(one);
            AudioDeviceInfo device = one.getAudioDevice();
            if (who == uid && !one.isClientSilenced() && (device == null || device.getType() != AudioDeviceInfo.TYPE_REMOTE_SUBMIX)) return true;
        }
        return false;
    }

    /** The app has the phone and its microphone back. */
    @Override
    public synchronized void close() {
        if (!isOpen) return;
        isOpen = false;
        unregister(); // first, so that the app never plays or records into nothing
        stop(ignoring);
        stop(playing);
        listener.release();
        speaker.release();
    }

    private void unregister() {
        try {
            AudioManager.class.getMethod("unregisterAudioPolicy", policy.getClass()).invoke(audio, policy);
        } catch (ReflectiveOperationException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The calls that this one app plays, or everything that it records. */
    private static Object mix(int uid, int role, int channels) throws ReflectiveOperationException {
        Class<?> ruleType = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilder = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object rule = ruleBuilder.getConstructor().newInstance();
        ruleBuilder.getMethod("setTargetMixRole", int.class).invoke(rule, role);
        ruleBuilder.getMethod("addMixRule", int.class, Object.class).invoke(rule, MATCH_UID, uid);
        if (role == PLAYERS) {
            AudioAttributes call = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build();
            ruleBuilder.getMethod("addMixRule", int.class, Object.class).invoke(rule, MATCH_USAGE, call); // both have to be true
        }
        Class<?> mixBuilder = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mix = mixBuilder.getConstructor(ruleType).newInstance(ruleBuilder.getMethod("build").invoke(rule));
        mixBuilder.getMethod("setFormat", AudioFormat.class).invoke(mix, format(48_000, channels));
        mixBuilder.getMethod("setRouteFlags", int.class).invoke(mix, LOOP_BACK);
        return mixBuilder.getMethod("build").invoke(mix);
    }

    private static AudioFormat format(int rate, int channels) {
        return new AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(channels).build();
    }

    /** Lead to the mix. */
    private static AudioAttributes attributes(Object mix, int preset) throws ReflectiveOperationException {
        AudioAttributes.Builder builder = new AudioAttributes.Builder();
        Class<?> type = AudioAttributes.Builder.class;
        if (preset == 0) type.getMethod("setUsage", int.class).invoke(builder, VIRTUAL_SOURCE);
        else type.getMethod("setInternalCapturePreset", int.class).invoke(builder, preset);
        Method address = mix.getClass().getDeclaredMethod("getRegistration");
        address.setAccessible(true);
        type.getMethod("addTag", String.class).invoke(builder, "addr=" + address.invoke(mix));
        if (preset != 0) type.getMethod("addTag", String.class).invoke(builder, "fixedVolume");
        return builder.build();
    }
}
