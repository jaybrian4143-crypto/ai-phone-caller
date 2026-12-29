package dev.aiphonecaller;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** How a conversation and its result look, during the call and later. */
final class Conversations {
    private Conversations() {}

    static View line(Context context, LiveCall.Entry entry) {
        boolean spoken = entry.kind() == LiveCall.Kind.AI || entry.kind() == LiveCall.Kind.OTHER;
        TextView line = new TextView(context, null, 0, spoken ? R.style.Body : R.style.Label);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        place.bottomMargin = dp(context, 9);
        line.setTextIsSelectable(spoken);
        switch (entry.kind()) {
            case AI -> {
                String text = entry.text() + (entry.interrupted() ? context.getString(R.string.cut_off) : "");
                line.setText(text);
                line.setBackgroundResource(R.drawable.bubble_ai);
                line.setTextColor(context.getColor(R.color.on_fill));
                line.setContentDescription(context.getString(R.string.ai_said, text));
                place.gravity = Gravity.END;
                place.setMarginStart(dp(context, 44));
            }
            case OTHER -> {
                boolean pending = entry.text().isEmpty();
                line.setText(pending ? context.getString(R.string.other_speaking) : entry.text());
                line.setBackgroundResource(R.drawable.bubble_other);
                if (pending) line.setTextColor(context.getColor(R.color.text_secondary));
                line.setContentDescription(context.getString(R.string.other_said, line.getText()));
                place.gravity = Gravity.START;
                place.setMarginEnd(dp(context, 44));
            }
            default -> {
                line.setText(entry.text());
                line.setGravity(Gravity.CENTER);
                if (entry.kind() == LiveCall.Kind.PROBLEM) line.setTextColor(context.getColor(R.color.danger));
                line.setTextSize(14);
                place.gravity = Gravity.CENTER_HORIZONTAL;
                place.topMargin = dp(context, 4);
            }
        }
        if (spoken) line.setPadding(dp(context, 15), dp(context, 10), dp(context, 15), dp(context, 11));
        line.setLayoutParams(place);
        return line;
    }

    /** The conclusion first, then every point with the words that prove it. */
    static View result(Context context, CallResult result) {
        LinearLayout card = card(context, context.getString(R.string.result_title), null);
        text(card, R.style.Heading, result.conclusion(), 2, 0);
        if (!result.proven()) text(card, R.style.Label, context.getString(R.string.not_proven), 2, R.color.danger);
        for (CallResult.Point point : result.points()) {
            String title = switch (point.kind()) {
                case ANSWER -> point.title();
                case PROMISE -> context.getString(R.string.kind_promise) + "\u3000" + point.title();
                case OPEN -> context.getString(R.string.kind_open) + "\u3000" + point.title();
            };
            text(card, R.style.Label, title, 14, point.kind() == CallResult.Kind.OPEN ? R.color.attention : R.color.accent);
            text(card, R.style.Body, point.detail(), 1, 0);
            if (!point.quote().isEmpty()) text(card, R.style.Label, context.getString(R.string.quoted, point.quote()), 2, 0);
            if (!point.proven()) text(card, R.style.Label, context.getString(R.string.not_proven), 2, R.color.danger);
        }
        return card;
    }

    static LinearLayout card(Context context, String label, String text) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.card);
        card.setPadding(dp(context, 18), dp(context, 16), dp(context, 18), dp(context, 16));
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        place.bottomMargin = dp(context, 14);
        card.setLayoutParams(place);
        if (label != null) text(card, R.style.Label, label, 0, 0);
        if (text != null) text(card, R.style.Body, text, 3, 0);
        return card;
    }

    static void text(LinearLayout parent, int style, String text, int marginTop, int color) {
        TextView view = new TextView(parent.getContext(), null, 0, style);
        view.setText(text);
        view.setTextIsSelectable(true);
        if (color != 0) view.setTextColor(parent.getContext().getColor(color));
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        place.topMargin = dp(parent.getContext(), marginTop);
        parent.addView(view, place);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
