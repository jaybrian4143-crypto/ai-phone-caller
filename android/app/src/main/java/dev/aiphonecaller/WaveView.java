package dev.aiphonecaller;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/** Bars that move with the voice: green for the AI, gray for the other party, dots for silence. */
public final class WaveView extends View {
    /** How far each bar follows the loudness, so that they look like a voice and not like a meter. */
    private static final float[] SHAPE = {0.35f, 0.72f, 1f, 0.55f, 0.82f, 0.4f};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean still = !ValueAnimator.areAnimatorsEnabled();
    private float shown;
    private float target;
    private int turn;

    public WaveView(Context context, AttributeSet attributes) {
        super(context, attributes);
        paint.setColor(context.getColor(R.color.accent));
    }

    /** Takes the loudness of both sides in percent. The louder one is shown. */
    void show(int heard, int spoken) {
        paint.setColor(getContext().getColor(spoken > 0 ? R.color.accent : R.color.text_secondary));
        int level = spoken > 0 ? spoken : heard;
        // Speech is rarely loud, so the lower part of the range gets most of the height.
        target = level < 3 ? 0 : (float) Math.sqrt(level / 100f);
        if (still) target = target > 0 ? 0.7f : 0;
        ++turn;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        shown += (target - shown) * 0.55f;
        int bars = SHAPE.length;
        float width = getWidth() / (bars * 1.9f);
        float step = (getWidth() - width) / (bars - 1);
        for (int i = 0; i < bars; ++i) {
            float share = SHAPE[still ? i : (i + turn) % bars];
            float height = Math.max(width, getHeight() * shown * share);
            float left = i * step;
            float top = (getHeight() - height) / 2;
            canvas.drawRoundRect(left, top, left + width, top + height, width / 2, width / 2, paint);
        }
    }
}
