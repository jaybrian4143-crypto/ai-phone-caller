package dev.aiphonecaller;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.RemoteException;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** What happens with incoming calls, and how the last ones went. */
public final class AnsweringActivity extends Page {
    /** The part that the user fills in. */
    static final class Form {
        final RadioGroup mode;
        final EditText wait;
        final EditText never;
        final Switch all;
        final Map<OtherApp, Switch> apps = new EnumMap<>(OtherApp.class);
        final EditText hours;
        final EditText reason;
        final EditText greeting;
        final EditText callGreeting;
        final Switch ringsAlways;
        final Switch records;
        final EditText holder;

        Form(LinearLayout parent, Answering now) {
            Context context = parent.getContext();
            label(parent, context.getString(R.string.answering_intro));
            LinearLayout card = Conversations.card(context, context.getString(R.string.mode_label), null);
            mode = new RadioGroup(context);
            choice(R.id.mode_off, R.string.mode_off, R.string.mode_off_text);
            choice(R.id.mode_trial, R.string.mode_trial, R.string.mode_trial_text);
            choice(R.id.mode_unanswered, R.string.mode_unanswered, R.string.mode_unanswered_text);
            mode.check(switch (now.mode()) {
                case OFF -> R.id.mode_off;
                case TRIAL -> R.id.mode_trial;
                case UNANSWERED -> R.id.mode_unanswered;
            });
            card.addView(mode);
            parent.addView(card);
            wait = field(parent, R.id.answering_wait, R.string.wait_label, R.string.wait_text, 0, InputType.TYPE_CLASS_NUMBER, String.valueOf(now.waitSeconds()));
            all = toggle(parent, R.id.answering_all, R.string.all_title, R.string.all_text, now.isForAll());
            if (now.isForAll()) label(parent, context.getString(R.string.all_until, PastCallsActivity.when(context, now.allUntil())));
            label(parent, context.getString(R.string.apps_text));
            for (OtherApp one : OtherApp.values()) {
                String title = context.getString(R.string.apps_title, one.title);
                apps.put(one, toggle(parent, one.id, title, context.getString(one.about, context.getString(R.string.whatsapp_terms)), now.apps().contains(one.app)));
            }
            hours = field(parent, R.id.answering_hours, R.string.hours_label, R.string.hours_text, 0, InputType.TYPE_CLASS_NUMBER, String.valueOf(now.allHours()));
            reason = field(parent, R.id.answering_reason, R.string.reason_label, R.string.reason_text, R.string.reason_hint, InputType.TYPE_CLASS_TEXT, now.reason());
            reason.setFilters(new InputFilter[] {new InputFilter.LengthFilter(Answering.LONGEST_REASON)});
            greeting = field(parent, R.id.answering_greeting, R.string.greeting_label, R.string.greeting_text, 0,
                    InputType.TYPE_CLASS_TEXT, now.greeting().isEmpty() ? context.getString(R.string.greeting_usual) : now.greeting());
            greeting.setFilters(new InputFilter[] {new InputFilter.LengthFilter(Answering.LONGEST_GREETING)});
            wrap(greeting);
            label(parent, context.getString(R.string.greeting_fixed, now.always(context)));
            callGreeting = field(parent, R.id.answering_call_greeting, R.string.call_greeting_label, R.string.call_greeting_text, R.string.call_greeting_hint,
                    InputType.TYPE_CLASS_TEXT, now.callGreeting());
            callGreeting.setFilters(new InputFilter[] {new InputFilter.LengthFilter(Answering.LONGEST_GREETING)});
            wrap(callGreeting);
            records = toggle(parent, R.id.answering_records, R.string.records_title, R.string.records_text, now.records());
            holder = field(parent, R.id.answering_holder, R.string.holder_label, R.string.holder_text, R.string.holder_hint, InputType.TYPE_CLASS_TEXT, now.holder());
            holder.setFilters(new InputFilter[] {new InputFilter.LengthFilter(Answering.LONGEST_REASON)});
            ringsAlways = toggle(parent, R.id.answering_rings, R.string.rings_always_title, R.string.rings_always_text, now.ringsAlways());
            // The input type for phone numbers does not let line breaks through.
            never = field(parent, R.id.answering_never, R.string.never_label, R.string.never_text, 0,
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, String.join("\n", now.never()));
        }

        /** One line of words, but shown in as many as it needs. */
        private static void wrap(EditText field) {
            field.setHorizontallyScrolling(false);
            field.setMaxLines(8);
        }

        private void choice(int id, int title, int text) {
            Context context = mode.getContext();
            RadioButton button = new RadioButton(context);
            button.setId(id);
            button.setText(context.getString(R.string.choice, context.getString(title), context.getString(text)));
            button.setTextAppearance(R.style.Body);
            button.setButtonTintList(context.getColorStateList(R.color.switch_track));
            button.setPadding(Math.round(6 * context.getResources().getDisplayMetrics().density), 0, 0, 0);
            button.setMinHeight(Math.round(48 * context.getResources().getDisplayMetrics().density));
            mode.addView(button);
        }

        List<String> apps() {
            return apps.entrySet().stream().filter(one -> one.getValue().isChecked()).map(one -> one.getKey().app).collect(Collectors.toList());
        }

        Answering.Mode chosen() {
            int id = mode.getCheckedRadioButtonId();
            return id == R.id.mode_trial ? Answering.Mode.TRIAL : id == R.id.mode_unanswered ? Answering.Mode.UNANSWERED : Answering.Mode.OFF;
        }
    }

    private Answering before;
    private Form form;
    private LinearLayout rings;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.answering));
        try {
            before = Answering.load(this);
        } catch (IOException unreadable) {
            label(content, getString(R.string.not_loaded)); // saving now would overwrite what is there
            return;
        }
        form = new Form(content, before);
        rings = new LinearLayout(this);
        rings.setOrientation(LinearLayout.VERTICAL);
        content.addView(rings);
        mainButton(R.string.save, this::save);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (rings != null) load();
    }

    private void load() {
        new Thread(() -> {
            Answering.giveBackControl(this);
            List<RingLog.Entry> entries;
            try {
                entries = new RingLog(this).all();
            } catch (IOException unreadable) {
                runOnUiThread(() -> {
                    rings.removeAllViews();
                    label(rings, getString(R.string.rings_unreadable));
                    offerToDelete();
                });
                return;
            }
            runOnUiThread(() -> {
                show(rings, entries);
                if (!entries.isEmpty()) offerToDelete();
            });
        }, "rings").start();
    }

    private void offerToDelete() {
        quietButton(rings, R.string.delete_rings, () -> confirm(getString(R.string.delete_rings_question), R.string.delete, () -> {
            new RingLog(this).deleteAll();
            load();
        }));
    }

    static void show(LinearLayout parent, List<RingLog.Entry> entries) {
        Context context = parent.getContext();
        parent.removeAllViews();
        label(parent, context.getString(R.string.rings));
        long longest = entries.stream().filter(entry -> entry.end() == RingLog.End.MISSED).mapToLong(RingLog.Entry::rangMs).max().orElse(0);
        if (longest > 0) label(parent, context.getString(R.string.rings_longest, longest / 1000));
        if (entries.isEmpty()) label(parent, context.getString(R.string.rings_empty));
        for (RingLog.Entry entry : entries) {
            String who = entry.number().isEmpty() ? context.getString(R.string.hidden_number) : Look.phoneNumber(Look.nameOf(context, entry.number()));
            LinearLayout card = Conversations.card(context, PastCallsActivity.when(context, entry.time()), null);
            Conversations.text(card, R.style.Heading, who, 2, 0);
            Conversations.text(card, R.style.Body, ending(context, entry), 2, 0);
            if (entry.end() != RingLog.End.AI) {
                Conversations.text(card, R.style.Label, decision(context, entry), 2, entry.step() == Ring.ANSWER ? R.color.accent : 0);
            }
            parent.addView(card);
        }
    }

    static String ending(Context context, RingLog.Entry entry) {
        return context.getString(switch (entry.end()) {
            case TAKEN -> R.string.ring_taken;
            case DECLINED -> R.string.ring_declined;
            case MISSED -> R.string.ring_missed;
            case UNCLEAR -> R.string.ring_unclear;
            case AI -> R.string.ring_ai;
        }, entry.rangMs() / 1000);
    }

    private static String decision(Context context, RingLog.Entry entry) {
        return switch (entry.step()) {
            case Ring.ANSWER -> context.getString(R.string.would_answer, entry.answerAtMs() / 1000);
            case Ring.WAIT -> context.getString(R.string.too_short);
            case Ring.WARM_UP -> context.getString(entry.notReady() ? R.string.was_not_ready : R.string.too_short);
            case Ring.EMERGENCY -> context.getString(R.string.leaves_emergency);
            case Ring.NEVER_ANSWER -> context.getString(R.string.leaves_listed);
            case Ring.OTHER_CALL -> context.getString(R.string.leaves_other_call);
            case Ring.APP_BUSY -> context.getString(R.string.leaves_busy);
            default -> context.getString(R.string.leaves_app_call);
        };
    }

    private void save() {
        String seconds = form.wait.getText().toString().strip();
        int waitSeconds = seconds.matches("[0-9]{1,2}") ? Integer.parseInt(seconds) : 0;
        if (waitSeconds < Answering.SHORTEST_WAIT || waitSeconds > Answering.LONGEST_WAIT) {
            form.wait.requestFocus();
            tell(getString(R.string.wait_invalid));
            return;
        }
        String typed = form.hours.getText().toString().strip();
        int hours = typed.matches("[0-9]{1,3}") ? Integer.parseInt(typed) : 0;
        if (hours < 1 || hours > Answering.LONGEST_ALL_HOURS) {
            form.hours.requestFocus();
            tell(getString(R.string.hours_invalid));
            return;
        }
        List<String> numbers = People.split(form.never.getText().toString());
        if (!numbers.stream().allMatch(People::isComplete)) {
            form.never.requestFocus();
            tell(getString(R.string.never_invalid));
            return;
        }
        String reason = form.reason.getText().toString().strip().replaceAll("[\\s，。、！？,.!?]+$", "");
        // Saving something else does not start the time again.
        boolean goesOn = before.isForAll() && before.allHours() == hours;
        long until = !form.all.isChecked() ? 0 : goesOn ? before.allUntil() : System.currentTimeMillis() + hours * Answering.HOUR_MS;
        String greeting = form.greeting.getText().toString().strip();
        Answering wanted = new Answering(form.chosen(), waitSeconds, numbers, until, reason, form.ringsAlways.isChecked(), form.records.isChecked(),
                form.holder.getText().toString().strip(), greeting.equals(getString(R.string.greeting_usual)) ? "" : greeting,
                form.callGreeting.getText().toString().strip(), hours, form.apps());
        if (wanted.isOn() && !getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName())) {
            tell(getString(R.string.needs_battery));
            askForBattery();
        } else if (wanted.isOn() && !HelperLink.state(this).isReady()) {
            tell(getString(Preferences.debugsOnDemand(this) ? R.string.port_closed_text : R.string.needs_helper));
        } else if (wanted.isLive() && !AiService.chosen(this).vault(this).hasKey()) {
            tell(getString(R.string.key_needed_text));
        } else if (wanted.isLive() && !before.isLive()) {
            Look.show(new AlertDialog.Builder(this).setTitle(R.string.live_title).setMessage(getString(R.string.live_question, wanted.opening(this), AiService.chosen(this).title))
                    .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.live_start, (dialog, which) -> store(wanted)));
        } else {
            store(wanted);
        }
    }

    private void store(Answering wanted) {
        Button button = findViewById(R.id.main);
        button.setEnabled(false);
        button.setText(wanted.isLive() ? R.string.preparing_words : R.string.saving);
        new Thread(() -> {
            String result = storeAll(wanted);
            runOnUiThread(() -> {
                button.setEnabled(true);
                button.setText(R.string.save);
                if (!isFinishing()) tell(result);
            });
        }, "answering").start();
    }

    /** The words come first: without them the AI could not answer, and what was set before stays as it is. */
    private String storeAll(Answering wanted) {
        AiService service = AiService.chosen(this);
        try {
            if (wanted.isLive()) Recitals.prepare(this, service, service.vault(this).load(), wanted.words(this));
        } catch (GeneralSecurityException error) {
            return getString(R.string.problem_key, service.title);
        } catch (IOException problem) {
            return getString(R.string.not_prepared, CallService.explain(this, service, String.valueOf(problem.getMessage())));
        }
        try {
            if (!Answering.replace(this, before, wanted)) return getString(R.string.settings_changed);
            before = wanted;
        } catch (IOException error) {
            return getString(R.string.not_stored);
        }
        try {
            if (Answering.settleControl(this, null)) return getString(R.string.answering_saved); // it is so already
            try (HelperLink.Loan loan = HelperLink.ask(this)) {
                if (Answering.settleControl(this, loan.get())) return getString(R.string.answering_saved);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | RemoteException gone) {
            // Then it is not as it should be either.
        }
        return getString(wanted.isOn() ? R.string.not_allowed : R.string.not_taken_away);
    }

    @SuppressLint("BatteryLife") // calls have to be noticed while the phone sleeps
    private void askForBattery() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException none) {
            tell(getString(R.string.cannot_open));
        }
    }
}
