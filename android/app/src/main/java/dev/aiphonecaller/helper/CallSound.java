package dev.aiphonecaller.helper;

import android.content.Context;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;

import java.io.IOException;

/** The two directions of sound of one call. */
interface CallSound {
    /** What the other party hears: stereo at {@link CallAudio#SPEAK_RATE}. */
    interface Speaker {
        /** Blocks until there is room for it. */
        void play(short[] frame) throws IOException;

        /** Whether what is played really goes into the call. */
        boolean reachesCall();

        void close();
    }

    /** What the other party says: mono 16-bit PCM at {@link CallAudio#LISTEN_RATE}. To be given back with {@link #close}. */
    AudioRecord openListener();

    void close(AudioRecord listener);

    Speaker openSpeaker();

    /** Null, or in what way the other party may hear the room, or the room the other party. The call has to end then. */
    String leak();

    /** For the log, or null when there is nothing new. */
    default String describe() {
        return null;
    }

    static void write(AudioTrack track, short[] frame) throws IOException {
        int written = track.write(frame, 0, frame.length);
        if (written < 0) throw new IOException("write " + written);
    }

    /** The call of the SIM card. The microphone is turned off for it. */
    static CallSound ofPhone(Context shellContext, AudioManager audio) {
        return new CallSound() {
            @Override
            public AudioRecord openListener() {
                return CallAudio.openListener(shellContext);
            }

            @Override
            public void close(AudioRecord listener) {
                listener.release();
            }

            @Override
            public Speaker openSpeaker() {
                AudioTrack track = CallAudio.openSpeaker(shellContext, audio);
                return new Speaker() {
                    @Override
                    public void play(short[] frame) throws IOException {
                        write(track, frame);
                    }

                    @Override
                    public boolean reachesCall() {
                        return CallAudio.reachesCall(track);
                    }

                    @Override
                    public void close() {
                        track.release();
                    }
                };
            }

            @Override
            public String leak() {
                return null;
            }
        };
    }
}
