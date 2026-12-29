package dev.aiphonecaller;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import dev.aiphonecaller.core.AiConversation;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Turns the sound of a call into a small sound file: the caller on the left, the AI on the right. Works on
 * a thread of its own and never makes the conversation wait. Everything stays in memory, so nothing of a call
 * is ever on the phone unencrypted, and nothing is left if the app ends in the middle of it.
 */
final class Recorder {
    private static final String TAG = "AiRecorder";
    private static final int RATE = 24_000;
    private static final int BITS_PER_SECOND = 48_000;
    /** Ten seconds. */
    private static final int LONGEST_QUEUE = 500;
    private static final int FRAME_US = 20_000;
    private static final byte[] END = new byte[0];

    private final BlockingQueue<byte[]> frames = new ArrayBlockingQueue<>(LONGEST_QUEUE + 1);
    private final Thread work = new Thread(this::encode, "recorder");
    private volatile boolean isDiscarded;
    private int dropped;
    private byte[] result;

    Recorder() {
        work.start();
    }

    /** Both of the size of one frame. They are copied. */
    void add(byte[] caller, byte[] ai) {
        byte[] both = new byte[2 * AiConversation.FRAME_BYTES];
        for (int i = 0; i < AiConversation.FRAME_BYTES; i += 2) {
            both[2 * i] = caller[i];
            both[2 * i + 1] = caller[i + 1];
            both[2 * i + 2] = ai[i];
            both[2 * i + 3] = ai[i + 1];
        }
        if (frames.size() >= LONGEST_QUEUE || !frames.offer(both)) ++dropped;
    }

    /** The caller does not agree. */
    void discard() {
        isDiscarded = true;
        frames.clear();
        frames.offer(END);
    }

    /** The whole file, or null when there is none. */
    byte[] finish() throws InterruptedException {
        frames.put(END);
        work.join(15_000);
        if (dropped > 0) Log.w(TAG, dropped + " frames are missing");
        return isDiscarded || work.isAlive() ? null : result;
    }

    private void encode() {
        FileDescriptor memory = null;
        MediaCodec encoder = null;
        MediaMuxer file = null;
        try {
            memory = Os.memfd_create("recording", 0);
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BITS_PER_SECOND);
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            file = new MediaMuxer(memory, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            boolean hasSound = write(encoder, file);
            if (hasSound && !isDiscarded) {
                file.stop();
                result = readAll(memory);
            }
        } catch (IOException | ErrnoException | RuntimeException | InterruptedException error) {
            Log.e(TAG, "failed: " + error.getClass().getSimpleName());
        } finally {
            if (file != null) file.release();
            if (encoder != null) encoder.release();
            close(memory);
        }
    }

    private boolean write(MediaCodec encoder, MediaMuxer file) throws InterruptedException {
        MediaCodec.BufferInfo about = new MediaCodec.BufferInfo();
        int track = -1;
        long time = 0;
        byte[] waiting = null;
        boolean isFed = false;
        while (!isDiscarded) {
            if (!isFed) {
                if (waiting == null) waiting = frames.poll(10, TimeUnit.MILLISECONDS);
                int place = waiting == null ? -1 : encoder.dequeueInputBuffer(10_000);
                if (place >= 0) {
                    isFed = waiting == END;
                    encoder.getInputBuffer(place).put(waiting);
                    encoder.queueInputBuffer(place, 0, waiting.length, time, isFed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    time += FRAME_US;
                    waiting = null;
                }
            }
            int place = encoder.dequeueOutputBuffer(about, isFed ? 10_000 : 0);
            if (place == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = file.addTrack(encoder.getOutputFormat());
                file.start();
            } else if (place >= 0) {
                ByteBuffer data = encoder.getOutputBuffer(place);
                boolean isSound = about.size > 0 && (about.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                if (isSound) file.writeSampleData(track, data, about);
                encoder.releaseOutputBuffer(place, false);
                if ((about.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return track >= 0;
            }
        }
        return false;
    }

    private static byte[] readAll(FileDescriptor source) throws ErrnoException, IOException {
        byte[] bytes = new byte[(int) Os.fstat(source).st_size];
        Os.lseek(source, 0, OsConstants.SEEK_SET);
        for (int at = 0; at < bytes.length; ) {
            int count = Os.read(source, bytes, at, bytes.length - at);
            if (count <= 0) throw new IOException("cut off");
            at += count;
        }
        return bytes;
    }

    private static void close(FileDescriptor memory) {
        try {
            if (memory != null) Os.close(memory);
        } catch (ErrnoException ignored) {
            // Nothing is left to lose.
        }
    }
}
