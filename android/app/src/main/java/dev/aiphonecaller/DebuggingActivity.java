package dev.aiphonecaller;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Bundle;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;

import java.io.IOException;

/** Lets the user choose that debugging is on only while the AI needs it, and gets the phone ready for that. */
public final class DebuggingActivity extends Page {
    /** How long the dialog of Android may stay open. */
    private static final int ASK_MS = 60_000;

    private boolean isBusy;

    interface Actions {
        void allow();

        void connect();

        void choose(boolean onDemand);
    }

    private final Actions actions = new Actions() {
        @Override
        public void allow() {
            work(R.string.demand_working, () -> {
                try (HelperLink.Loan loan = HelperLink.ask(DebuggingActivity.this)) {
                    ICallHelper helper = loan.get();
                    if (helper == null) return getString(R.string.demand_needs_shizuku);
                    return helper.allowDebuggingSwitch() && Debugging.isAllowed(DebuggingActivity.this) ? null : getString(R.string.demand_not_allowed);
                } catch (RemoteException gone) {
                    return getString(R.string.helper_lost);
                }
            });
        }

        @Override
        public void connect() {
            work(R.string.demand_connecting, () -> {
                // The first time only the port that a computer has opened leads to the dialog. Later the key is known, and the Wi-Fi is enough.
                try {
                    if (HelperLink.meetDebugging(DebuggingActivity.this, ASK_MS)) return tryWireless();
                } catch (AdbConnection.NotAllowed refused) {
                    return getString(R.string.demand_refused);
                }
                if (!Preferences.knowsDebuggingKey(DebuggingActivity.this)) return getString(R.string.demand_needs_computer);
                return HelperLink.openPort(DebuggingActivity.this, () -> true) ? null : getString(R.string.demand_in_use);
            });
        }

        @Override
        public void choose(boolean onDemand) {
            work(R.string.demand_working, () -> {
                if (!HelperLink.onDemand(DebuggingActivity.this, onDemand)) return getString(R.string.demand_in_use);
                ReadyJob.clear(DebuggingActivity.this);
                return getString(onDemand ? R.string.demand_is_on : R.string.demand_is_off);
            });
        }
    };

    /** After a restart of the phone only wireless debugging can open the port again. Better that the user hears now if that does not work. */
    private String tryWireless() throws InterruptedException {
        try {
            HelperLink.openPort(this, () -> true);
            return null;
        } catch (IOException problem) {
            Log.w(Debugging.TAG, "connected, but not over wireless debugging: " + problem.getClass().getSimpleName());
            return getString(Debugging.hasPort(this) ? R.string.demand_not_wireless : R.string.demand_failed);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.demand_title));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!isBusy) refresh();
    }

    private void refresh() {
        content.removeAllViews();
        show(content, Debugging.isAllowed(this), Preferences.knowsDebuggingKey(this) && Debugging.hasPort(this), Preferences.debugsOnDemand(this),
                HelperLink.isLeftOn(this), actions);
    }

    /** @param isLeftOn whether the user has debugging on, although it is to be on only when it is needed
     *  @param actions null in a picture */
    static void show(LinearLayout parent, boolean isAllowed, boolean isConnected, boolean isOnDemand, boolean isLeftOn, Actions actions) {
        Context context = parent.getContext();
        label(parent, context.getString(R.string.demand_intro));
        Switch choice = toggle(parent, R.id.on_demand, R.string.demand_switch, R.string.demand_switch_text, isOnDemand);
        choice.setEnabled(isOnDemand || isAllowed && isConnected);
        if (actions != null) choice.setOnClickListener(ignored -> actions.choose(choice.isChecked()));
        if (isLeftOn) {
            LinearLayout card = Conversations.card(context, context.getString(R.string.left_on), context.getString(R.string.left_on_text));
            card.addView(button(context, R.string.switch_off, () -> actions.choose(true)), place(context));
            parent.addView(card);
        }
        step(parent, 1, R.string.demand_allow, R.string.demand_allow_text, isAllowed, true, () -> actions.allow());
        step(parent, 2, R.string.demand_connect, R.string.demand_connect_text, isConnected, isAllowed, () -> actions.connect()); // only after the first
        label(parent, context.getString(R.string.demand_risk));
    }

    private static void step(LinearLayout parent, int number, int title, int text, boolean isDone, boolean isPossible, Runnable action) {
        Context context = parent.getContext();
        LinearLayout card = Conversations.card(context, null, null);
        Conversations.text(card, R.style.Heading, isDone ? context.getString(R.string.step_done, context.getString(title)) : context.getString(R.string.step_open, number, context.getString(title)),
                0, isDone ? R.color.accent : 0);
        Conversations.text(card, R.style.Body, context.getString(text), 4, 0);
        if (!isDone && isPossible) card.addView(button(context, title, action), place(context));
        parent.addView(card);
    }

    private static Button button(Context context, int title, Runnable action) {
        Button button = new Button(context, null, 0, R.style.Pill_Small);
        button.setText(title);
        button.setOnClickListener(ignored -> action.run());
        return button;
    }

    private static LinearLayout.LayoutParams place(Context context) {
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        place.topMargin = Math.round(12 * context.getResources().getDisplayMetrics().density);
        return place;
    }

    private interface Work {
        /** What to tell the user, or null. */
        String run() throws IOException, InterruptedException;
    }

    /** One thing at a time, with nothing to press in between. */
    private void work(int meanwhile, Work work) {
        if (isBusy) return;
        isBusy = true;
        content.removeAllViews();
        label(content, getString(meanwhile));
        new Thread(() -> {
            String told;
            try {
                told = work.run();
            } catch (IOException problem) {
                told = problem.getMessage() == null || problem.getCause() != null ? getString(R.string.demand_failed) : problem.getMessage();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                told = getString(R.string.demand_failed);
            }
            String said = told;
            runOnUiThread(() -> {
                isBusy = false;
                if (isFinishing() || isDestroyed()) return;
                refresh();
                if (said != null) tell(said);
            });
        }, "debugging").start();
    }
}
