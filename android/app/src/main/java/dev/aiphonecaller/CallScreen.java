package dev.aiphonecaller;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** A running or finished call: what is being said, the button that ends it, and later the result. */
final class CallScreen {
    final View view;
    private final Context context;
    private final TextView who;
    private final TextView stage;
    private final WaveView wave;
    private final ScrollView scroll;
    private final LinearLayout entries;
    private final TextView cost;
    private final View urgent;
    private final TextView urgentReason;
    private final Button takeOver;
    private final Button hangUp;
    private final Button done;
    private boolean isChoosing;
    private int shownCall = -1;
    private int shownVersion = -1;
    private LiveCall.Outcome shownOutcome;
    private List<LiveCall.Entry> shown = List.of();

    interface Actions {
        void hangUp();

        /** The user wants to talk to the caller themself. */
        void takeOver();

        /** The user does not want to talk to the caller now; the AI goes on. */
        void refuse();

        void leave();
    }

    CallScreen(Context context, Actions actions) {
        this.context = context;
        view = LayoutInflater.from(context).inflate(R.layout.call, null);
        who = view.findViewById(R.id.who);
        stage = view.findViewById(R.id.stage);
        wave = view.findViewById(R.id.wave);
        scroll = view.findViewById(R.id.scroll);
        entries = view.findViewById(R.id.entries);
        cost = view.findViewById(R.id.cost);
        urgent = view.findViewById(R.id.urgent);
        urgentReason = view.findViewById(R.id.urgent_reason);
        takeOver = view.findViewById(R.id.take_over);
        hangUp = view.findViewById(R.id.hang_up);
        done = view.findViewById(R.id.done);
        Look.withIcon(hangUp, R.drawable.ic_phone);
        takeOver.setOnClickListener(ignored -> actions.takeOver());
        view.findViewById(R.id.refuse).setOnClickListener(ignored -> actions.refuse());
        hangUp.setOnClickListener(ignored -> actions.hangUp());
        done.setOnClickListener(ignored -> actions.leave());
    }

    /** @param isLocked whether anybody could be looking: then only who is waiting may be seen, not what was said */
    void show(LiveCall.Snapshot call, boolean isLocked) {
        boolean over = call.stage() == LiveCall.Stage.ENDED;
        setText(who, Look.phoneNumber(call.who()));
        setText(stage, describe(call));
        stage.setTextColor(context.getColor(over ? R.color.text_secondary : R.color.accent));
        Look.visible(wave, !over);
        if (!over) wave.show(call.heard(), call.spoken());
        if (call.cost() > 0) setText(cost, Look.price(context, call.cost()));
        Look.visible(cost, call.cost() > 0);
        boolean isTalking = call.stage() == LiveCall.Stage.TALKING;
        Look.visible(urgent, isTalking && call.urgent() != null);
        if (call.urgent() != null) setText(urgentReason, isLocked ? context.getString(R.string.urgent_locked) : call.urgent());
        scroll.setVisibility(isLocked ? View.INVISIBLE : View.VISIBLE);
        Look.visible(takeOver, isTalking && call.canBeTaken());
        Look.visible(hangUp, !over);
        if (isChoosing != (call.stage() == LiveCall.Stage.CHOOSING)) {
            isChoosing = !isChoosing; // there is nothing to hang up yet
            hangUp.setText(isChoosing ? R.string.cancel : R.string.hang_up);
            hangUp.setContentDescription(null);
            if (!isChoosing) Look.withIcon(hangUp, R.drawable.ic_phone);
        }
        Look.visible(done, over);

        if (call.id() != shownCall || call.outcome() != shownOutcome) {
            entries.removeAllViews(); // another call, or the result has arrived
            shown = List.of();
            shownVersion = -1;
            shownCall = call.id();
            shownOutcome = call.outcome();
            showResult(call);
            if (over) scroll.post(() -> scroll.scrollTo(0, 0));
        }
        if (call.version() != shownVersion) {
            shownVersion = call.version();
            showEntries(call.entries(), !over);
        }
    }

    private void showResult(LiveCall.Snapshot call) {
        switch (call.outcome()) {
            case NONE -> { }
            case WORKING -> entries.addView(Conversations.card(context, context.getString(R.string.result_title), context.getString(R.string.result_working)));
            case FAILED -> entries.addView(Conversations.card(context, context.getString(R.string.result_title), context.getString(R.string.result_failed)));
            case READY -> entries.addView(Conversations.result(context, call.result()));
        }
    }

    /** Only touches what has changed, so that a screen reader and the reader's place are left alone. */
    private void showEntries(List<LiveCall.Entry> all, boolean follow) {
        int above = shownOutcome == LiveCall.Outcome.NONE ? 0 : 1;
        // Somebody who reads further up must not be pulled down by the next sentence.
        boolean atEnd = entries.getHeight() - scroll.getScrollY() - scroll.getHeight() < 80 * context.getResources().getDisplayMetrics().density;
        for (int i = 0; i < all.size(); ++i) {
            if (i < shown.size() && shown.get(i).equals(all.get(i))) continue;
            if (above + i < entries.getChildCount()) entries.removeViewAt(above + i);
            entries.addView(Conversations.line(context, all.get(i)), above + i);
        }
        while (entries.getChildCount() > above + all.size()) entries.removeViewAt(entries.getChildCount() - 1);
        shown = all;
        if (follow && atEnd) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private String describe(LiveCall.Snapshot call) {
        String time = Look.duration(call.talkMs());
        return switch (call.stage()) {
            case NONE, CONNECTING -> context.getString(R.string.stage_connecting);
            case CHOOSING -> context.getString(R.string.stage_choosing, call.who());
            case CALLING -> context.getString(R.string.stage_calling);
            case TALKING -> context.getString(call.spoken() > 0 ? R.string.stage_ai_speaks : R.string.stage_ai_listens, time);
            case ENDED -> call.talkMs() > 0 ? context.getString(R.string.stage_ended_after, time) : context.getString(R.string.stage_ended);
        };
    }

    /** Setting the same text again would make a screen reader repeat it. */
    private static void setText(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
    }
}
