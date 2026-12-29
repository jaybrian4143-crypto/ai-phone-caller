package dev.aiphonecaller;

import android.content.Context;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.IOException;

/** Plays the recording of one call. The sound is decrypted into memory only. */
final class RecordingCard implements SeekBar.OnSeekBarChangeListener, Runnable {
    private static final long LOOK_EVERY_MS = 250;

    final LinearLayout view;
    private final Context context;
    private final long time;
    private final Button play;
    private final SeekBar position;
    private final TextView clock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaPlayer player;

    RecordingCard(Context context, long time) {
        this.context = context;
        this.time = time;
        view = Conversations.card(context, null, null);
        Conversations.text(view, R.style.Heading, context.getString(R.string.recording), 0, 0);
        Conversations.text(view, R.style.Label, context.getString(R.string.recording_text), 2, 0);
        position = new SeekBar(context);
        position.setContentDescription(context.getString(R.string.recording_position));
        position.setMinimumHeight(Math.round(48 * context.getResources().getDisplayMetrics().density));
        position.setProgressTintList(context.getColorStateList(R.color.accent));
        position.setThumbTintList(context.getColorStateList(R.color.accent));
        position.setEnabled(false);
        position.setOnSeekBarChangeListener(this);
        view.addView(position);
        clock = new TextView(context, null, 0, R.style.Label);
        view.addView(clock);
        play = new Button(context, null, 0, R.style.Pill_Small);
        play.setText(R.string.play);
        play.setOnClickListener(ignored -> toggle());
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        place.topMargin = Math.round(8 * context.getResources().getDisplayMetrics().density);
        view.addView(play, place);
    }

    private void toggle() {
        if (player == null) {
            play.setEnabled(false);
            new Thread(this::load, "recording").start();
        } else if (player.isPlaying()) {
            player.pause();
            play.setText(R.string.play);
        } else {
            start();
        }
    }

    private void load() {
        MediaPlayer loaded = new MediaPlayer();
        try {
            byte[] sound = new PastCalls(context).loadRecording(time);
            if (sound == null) throw new IOException("gone");
            loaded.setDataSource(new InMemory(sound));
            loaded.prepare();
        } catch (IOException | RuntimeException error) {
            loaded.release();
            handler.post(() -> clock.setText(R.string.recording_unreadable));
            return;
        }
        handler.post(() -> {
            if (!view.isAttachedToWindow()) {
                loaded.release();
                return;
            }
            player = loaded;
            player.setOnCompletionListener(ignored -> play.setText(R.string.play));
            position.setMax(player.getDuration());
            position.setEnabled(true);
            play.setEnabled(true);
            start();
        });
    }

    private void start() {
        player.start();
        play.setText(R.string.pause);
        handler.removeCallbacks(this);
        run();
    }

    @Override
    public void run() {
        if (player == null) return;
        position.setProgress(player.getCurrentPosition());
        clock.setText(Look.duration(player.getCurrentPosition()) + " / " + Look.duration(player.getDuration()));
        if (player.isPlaying()) handler.postDelayed(this, LOOK_EVERY_MS);
    }

    /** Has to be called when the screen goes away. */
    void stop() {
        handler.removeCallbacks(this);
        if (player != null) player.release();
        player = null;
        play.setText(R.string.play);
        position.setEnabled(false);
    }

    @Override
    public void onProgressChanged(SeekBar bar, int progress, boolean byUser) {
        if (byUser && player != null) {
            player.seekTo(progress);
            clock.setText(Look.duration(progress) + " / " + Look.duration(player.getDuration()));
        }
    }

    @Override
    public void onStartTrackingTouch(SeekBar bar) {}

    @Override
    public void onStopTrackingTouch(SeekBar bar) {}

    static final class InMemory extends MediaDataSource {
        private final byte[] content;

        InMemory(byte[] content) {
            this.content = content;
        }

        @Override
        public int readAt(long from, byte[] target, int offset, int size) {
            if (from >= content.length) return -1;
            int count = (int) Math.min(size, content.length - from);
            System.arraycopy(content, (int) from, target, offset, count);
            return count;
        }

        @Override
        public long getSize() {
            return content.length;
        }

        @Override
        public void close() {}
    }
}
