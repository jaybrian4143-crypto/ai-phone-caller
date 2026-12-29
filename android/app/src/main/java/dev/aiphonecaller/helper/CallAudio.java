package dev.aiphonecaller.helper;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;

import java.lang.reflect.Constructor;

/** Opens the two audio directions of a cellular call. Works only with the shell identity. */
@SuppressLint("MissingPermission")
final class CallAudio {
    /** Mono. The AI service uses the same rate. */
    static final int LISTEN_RATE = 24000;
    /** Stereo: the only layout the call uplink offers, verified at this rate on the S22. */
    static final int SPEAK_RATE = 48000;

    private CallAudio() {}

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
    static AudioManager manager(Context shellContext) throws ReflectiveOperationException {
        // getSystemService would return an instance that is tied to the wrong package.
        Constructor<AudioManager> constructor = AudioManager.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        return constructor.newInstance(shellContext);
    }

    static AudioDeviceInfo telephonyDevice(AudioManager audio, int direction) {
        for (AudioDeviceInfo device : audio.getDevices(direction)) {
            if (device.getType() == AudioDeviceInfo.TYPE_TELEPHONY) return device;
        }
        return null;
    }

    /** What the other party says. The caller releases it. */
    static AudioRecord openListener(Context shellContext) {
        AudioFormat format = new AudioFormat.Builder().setSampleRate(LISTEN_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
        AudioRecord record = new AudioRecord.Builder().setContext(shellContext)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(format).setBufferSizeInBytes(LISTEN_RATE).build();
        record.startRecording();
        return record;
    }

    /** What the other party hears. The caller releases it. */
    static AudioTrack openSpeaker(Context shellContext, AudioManager audio) {
        AudioFormat format = new AudioFormat.Builder().setSampleRate(SPEAK_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
        AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        AudioTrack track = new AudioTrack.Builder().setContext(shellContext).setAudioAttributes(attributes)
                .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(SPEAK_RATE * 4 / 5).build();
        // Without an explicit choice the sound would come out of the phone instead of the call.
        track.setPreferredDevice(telephonyDevice(audio, AudioManager.GET_DEVICES_OUTPUTS));
        track.play();
        return track;
    }

    static boolean reachesCall(AudioTrack track) {
        AudioDeviceInfo device = track.getRoutedDevice();
        return device != null && device.getType() == AudioDeviceInfo.TYPE_TELEPHONY;
    }
}
