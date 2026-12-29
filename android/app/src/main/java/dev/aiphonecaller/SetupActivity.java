package dev.aiphonecaller;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;

import rikka.shizuku.Shizuku;

/** Guides through what has to be set once so that Shizuku goes on without Wi-Fi and comes back by itself after a restart. */
public final class SetupActivity extends Page {
    /** @param done null when the app has no way to tell */
    record Step(int title, int text, Boolean done, int action, Runnable open) {}

    @Override
    protected void onResume() {
        super.onResume();
        title(getString(R.string.setup_title));
        content.removeAllViews();
        PowerManager power = getSystemService(PowerManager.class);
        boolean running = Shizuku.pingBinder();
        if (running) ReadyJob.clear(this);
        row(content, R.drawable.ic_shield, getString(R.string.demand_title), getString(R.string.demand_row), () -> startActivity(new Intent(this, DebuggingActivity.class)));
        show(content, new Step[] {
                new Step(R.string.step_debugging, R.string.step_debugging_text, setting("adb_enabled") == 1, R.string.open_developer, this::openDeveloper),
                new Step(R.string.step_timeout, R.string.step_timeout_text, setting("adb_allowed_connection_time") == 0, R.string.open_developer, this::openDeveloper),
                new Step(R.string.step_wifi, R.string.step_wifi_text, setting("adb_wifi_enabled") == 1, R.string.open_developer, this::openDeveloper),
                new Step(R.string.step_pair, R.string.step_pair_text, null, R.string.open_shizuku, this::openShizuku),
                new Step(R.string.step_usb, R.string.step_usb_text, null, R.string.open_developer, this::openDeveloper),
                new Step(R.string.step_running, R.string.step_running_text, running, R.string.open_shizuku, this::openShizuku),
                new Step(R.string.step_battery, R.string.step_battery_text, power.isIgnoringBatteryOptimizations(getPackageName()), R.string.open_battery, this::askForBattery),
        });
    }

    /**
     * Android ends everything that was started over adb once neither USB debugging nor wireless debugging is on, and the
     * latter goes with the Wi-Fi. True as well when the phone does not tell.
     */
    static boolean staysWithoutWifi(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), "adb_enabled", 1) != 0;
    }

    static void show(LinearLayout parent, Step[] steps) {
        Context context = parent.getContext();
        Page.label(parent, context.getString(R.string.setup_intro) + "\n" + context.getString(R.string.setup_order));
        for (int i = 0; i < steps.length; ++i) {
            Step step = steps[i];
            String title = context.getString(step.title());
            boolean done = Boolean.TRUE.equals(step.done());
            LinearLayout card = Conversations.card(context, null, null);
            Conversations.text(card, R.style.Heading, done ? context.getString(R.string.step_done, title) : context.getString(R.string.step_open, i + 1, title),
                    0, done ? R.color.accent : 0);
            if (!done) {
                Conversations.text(card, R.style.Body, context.getString(step.text()), 4, 0);
                Button open = new Button(context, null, 0, R.style.Pill_Small);
                open.setText(step.action());
                open.setOnClickListener(ignored -> step.open().run());
                LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                place.topMargin = Math.round(12 * context.getResources().getDisplayMetrics().density);
                card.addView(open, place);
            }
            parent.addView(card);
        }
        Page.label(parent, context.getString(R.string.setup_risk));
    }

    /** -1 when the phone does not tell. */
    private long setting(String name) {
        return Settings.Global.getLong(getContentResolver(), name, -1);
    }

    private void openDeveloper() {
        open(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
    }

    private void openShizuku() {
        open(Look.shizuku(this));
    }

    private void askForBattery() {
        open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", getPackageName(), null)));
    }

    private void open(Intent screen) {
        try {
            startActivity(screen);
        } catch (ActivityNotFoundException none) {
            tell(getString(R.string.cannot_open));
        }
    }
}
