package dev.aiphonecaller;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.format.DateUtils;
import android.widget.LinearLayout;

import java.util.List;

/** The calls of the last 30 days. */
public final class PastCallsActivity extends Page {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.all_calls));
    }

    @Override
    protected void onResume() {
        super.onResume();
        new Thread(() -> {
            List<PastCalls.PastCall> calls = new PastCalls(this).all();
            runOnUiThread(() -> {
                content.removeAllViews();
                Page.row(content, R.drawable.ic_shield, getString(R.string.requests), getString(R.string.requests_row),
                        () -> startActivity(new Intent(this, RequestsActivity.class)));
                if (calls.isEmpty()) label(content, getString(R.string.calls_empty));
                for (PastCalls.PastCall call : calls) row(content, call);
            });
        }, "past-calls").start();
    }

    static void row(LinearLayout parent, PastCalls.PastCall call) {
        Context context = parent.getContext();
        String what = call.result() == null ? call.task() : call.result().conclusion();
        Page.row(parent, call.incoming() ? R.drawable.ic_incoming : R.drawable.ic_history, Look.phoneNumber(call.who()), when(context, call.time()) + "\u3000" + what,
                () -> context.startActivity(new Intent(context, PastCallActivity.class).putExtra(PastCallActivity.TIME, call.time())));
    }

    static String when(Context context, long time) {
        return DateUtils.formatDateTime(context, time, DateUtils.isToday(time) ? DateUtils.FORMAT_SHOW_TIME
                : DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_ABBREV_MONTH);
    }
}
