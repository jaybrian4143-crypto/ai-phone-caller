package dev.aiphonecaller;

import android.content.Context;
import android.graphics.Rect;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Arrays;
import java.util.List;

/** Whom to call and what about, with what has been stored for that. */
final class HomeScreen {
    private static final int RECENT_CALLS = 3;

    interface Actions {
        void openSettings();

        void openShizuku();

        void openSetup();

        void reconnect();

        void pickContact();

        /** Opens what is stored about the person, or a new entry when person is null. */
        void editPerson(People.Person person, String number);

        void openPeople();

        void openAnswering();

        void openAssistants();

        void openCalls();

        void saveTask(String text);

        void deleteTask(Tasks.Task task);

        /** The number consists of digits, with an optional plus sign in front. */
        void call(String number, String task);

        /** The user chooses the other party in that app and calls them there.
         *  @param person whom they are going to call, or null when they do not say */
        void callIn(OtherApp app, People.Person person, String task);
    }

    final View view;
    private final Actions actions;
    private final Context context;
    private final TextView status;
    private final View notice;
    private final TextView noticeTitle;
    private final TextView noticeText;
    private final Button noticeAction;
    private final EditText number;
    private final TextView numberProblem;
    private final TextView person;
    private final EditText task;
    private final TextView taskProblem;
    private final LinearLayout tasks;
    private final LinearLayout more;
    private final LinearLayout ways;
    private final LinearLayout whom;
    private final Button call;
    /** Where the user places the call for the AI, or null to call a number. */
    private OtherApp where;
    /** The id of the person that the user is going to call there, or empty. */
    private String chosen = "";
    private List<People.Person> people = List.of();
    private List<Tasks.Task> saved = List.of();
    private boolean ready;

    HomeScreen(Context context, Actions actions) {
        this.context = context;
        this.actions = actions;
        view = LayoutInflater.from(context).inflate(R.layout.home, null);
        status = view.findViewById(R.id.status);
        notice = view.findViewById(R.id.notice);
        noticeTitle = view.findViewById(R.id.notice_title);
        noticeText = view.findViewById(R.id.notice_text);
        noticeAction = view.findViewById(R.id.notice_action);
        number = view.findViewById(R.id.number);
        numberProblem = view.findViewById(R.id.number_problem);
        person = view.findViewById(R.id.person);
        task = view.findViewById(R.id.task);
        taskProblem = view.findViewById(R.id.task_problem);
        tasks = view.findViewById(R.id.tasks);
        more = view.findViewById(R.id.more);
        ways = view.findViewById(R.id.ways);
        whom = view.findViewById(R.id.whom);
        call = view.findViewById(R.id.call);
        call.setOnClickListener(ignored -> tryToCall());
        view.findViewById(R.id.settings).setOnClickListener(ignored -> actions.openSettings());
        view.findViewById(R.id.contacts).setOnClickListener(ignored -> actions.pickContact());
        whenEdited(number, () -> {
            Look.visible(numberProblem, false);
            showPerson();
        });
        whenEdited(task, () -> {
            Look.visible(taskProblem, false);
            showTasks();
        });
        showTasks();
        choose(null);
    }

    /** How to call: a number, or somebody in one of the other apps that are on this phone.
     *  @param app null for a number */
    void choose(OtherApp app) {
        if (where != app) chosen = "";
        where = app;
        Look.visible(view.findViewById(R.id.number_card), app == null);
        Look.visible(view.findViewById(R.id.place_card), app != null);
        if (app != null) {
            view.<TextView>findViewById(R.id.place_title).setText(context.getString(R.string.place_title, app.title));
            String text = context.getString(R.string.place_text, app.title, AiService.chosen(context).title);
            view.<TextView>findViewById(R.id.place_text).setText(app == OtherApp.WHATSAPP ? text + "\n\n" + context.getString(R.string.whatsapp_terms) : text);
        }
        call.setText(app == null ? context.getString(R.string.call_with_ai) : context.getString(R.string.open_app, app.title));
        Look.withIcon(call, R.drawable.ic_phone);
        List<OtherApp> there = Arrays.stream(OtherApp.values()).filter(one -> one.open(context) != null).toList();
        ways.removeAllViews();
        Look.visible((View) ways.getParent(), !there.isEmpty());
        way(context.getString(R.string.by_number), null);
        there.forEach(one -> way(one.title, one));
        showWhom();
    }

    /** Those who have a name in this app. The AI gets only what is stored about the one that is chosen. */
    private void showWhom() {
        whom.removeAllViews();
        List<People.Person> there = where == null ? List.of() : people.stream().filter(one -> one.isIn(where)).toList();
        if (there.stream().noneMatch(one -> one.id().equals(chosen))) chosen = "";
        Look.visible(view.findViewById(R.id.whom_label), where != null);
        Look.visible((View) whom.getParent(), where != null);
        if (where == null) return;
        if (!there.isEmpty()) person(context.getString(R.string.whom_nobody), "");
        there.forEach(one -> person(one.name(), one.id()));
        chip(whom, context.getString(R.string.whom_new), () -> actions.editPerson(null, ""));
    }

    private void person(String name, String id) {
        mark(chip(whom, name, () -> {
            chosen = id;
            showWhom();
        }), chosen.equals(id));
    }

    private void way(String title, OtherApp app) {
        mark(chip(ways, title, () -> choose(app)), where == app);
    }

    private void mark(Button chip, boolean isChosen) {
        chip.setBackgroundResource(isChosen ? R.drawable.pill_accent : R.drawable.pill_soft);
        chip.setTextColor(context.getColor(isChosen ? R.color.on_fill : R.color.on_accent_soft));
        chip.setSelected(isChosen); // a screen reader says so
    }

    /** @param staysWithoutWifi whether Shizuku goes on when the phone leaves the Wi-Fi */
    void show(HelperLink.State state, boolean hasKey, boolean staysWithoutWifi) {
        ready = state.isReady() && hasKey;
        boolean soon = state == HelperLink.State.CONNECTING;
        status.setText(ready ? R.string.status_ready : soon ? R.string.status_connecting : R.string.status_not_ready);
        status.setTextColor(context.getColor(ready ? R.color.accent : soon ? R.color.text_secondary : R.color.attention));
        switch (state) {
            case WAITING_FOR_SHIZUKU -> {
                if (staysWithoutWifi) notice(R.string.shizuku_off, R.string.shizuku_off_text, R.string.open_shizuku, actions::openShizuku);
                else notice(R.string.shizuku_off, R.string.shizuku_wifi_text, R.string.show_steps, actions::openSetup);
            }
            case ASKING, DENIED -> notice(R.string.shizuku_denied, R.string.shizuku_denied_text, R.string.open_shizuku, actions::openShizuku);
            case PORT_CLOSED, KEY_UNKNOWN -> {
                boolean needsKey = state == HelperLink.State.KEY_UNKNOWN;
                notice(needsKey ? R.string.key_unknown : R.string.port_closed, needsKey ? R.string.debugging_key_unknown : R.string.port_closed_text, R.string.port_open_now, actions::openSetup);
                if (HelperLink.isLeftOn(context)) noticeText.append("\n\n" + context.getString(R.string.left_on) + "。" + context.getString(R.string.left_on_text));
            }
            case LEFT_ON -> {
                if (hasKey) notice(R.string.left_on, R.string.left_on_text, R.string.port_open_now, actions::openSetup);
                else notice(R.string.key_needed, R.string.key_needed_text, R.string.open_key, actions::openSettings);
            }
            case LOST -> notice(R.string.helper_lost, R.string.helper_lost_text, R.string.reconnect, actions::reconnect);
            default -> {
                if (!hasKey) notice(R.string.key_needed, R.string.key_needed_text, R.string.open_key, actions::openSettings);
                else if (!staysWithoutWifi) notice(R.string.wifi_only, R.string.wifi_only_text, R.string.show_steps, actions::openSetup);
                else Look.visible(notice, false);
            }
        }
    }

    /** Takes over what is stored, after every return to this screen. */
    void show(List<People.Person> people, List<Tasks.Task> saved, List<PastCalls.PastCall> calls) {
        this.people = people;
        this.saved = saved;
        showPerson();
        showWhom();
        showTasks();
        more.removeAllViews();
        int waiting = Assistants.get(context).waiting().size();
        Page.row(more, R.drawable.ic_person, context.getString(R.string.people),
                people.isEmpty() ? context.getString(R.string.people_text) : context.getString(R.string.people_count, people.size()), actions::openPeople);
        Page.row(more, R.drawable.ic_incoming, context.getString(R.string.answering), context.getString(R.string.answering_text), actions::openAnswering);
        Page.row(more, R.drawable.ic_assistant, context.getString(R.string.assistants),
                waiting == 0 ? context.getString(R.string.assistants_text) : context.getString(R.string.errands_waiting, waiting), actions::openAssistants);
        if (!calls.isEmpty()) Page.label(more, context.getString(R.string.recent));
        calls.stream().limit(RECENT_CALLS).forEach(call -> PastCallsActivity.row(more, call));
        // Always there: it is the only way to the requests about personal data, which can come when no call is left.
        Page.row(more, R.drawable.ic_archive, context.getString(R.string.all_calls), context.getString(R.string.all_calls_text), actions::openCalls);
    }

    void setNumber(String digits) {
        number.setText(digits);
        number.setSelection(number.length());
    }

    void setTask(String text) {
        task.setText(text);
        task.setSelection(task.length());
    }

    private void showPerson() {
        String digits = People.digits(number.getText().toString());
        boolean complete = People.isComplete(digits);
        Look.visible(person, complete);
        if (!complete) return;
        People.Person known = people.stream().filter(one -> one.has(digits)).findFirst().orElse(null);
        person.setText(known == null ? context.getString(R.string.person_new) : context.getString(R.string.person_known, known.name()));
        person.setOnClickListener(ignored -> actions.editPerson(known, digits));
    }

    private void showTasks() {
        tasks.removeAllViews();
        String text = task.getText().toString().strip();
        for (Tasks.Task one : saved) {
            Button chip = chip(tasks, one.title(), () -> setTask(one.text()));
            chip.setOnLongClickListener(ignored -> {
                actions.deleteTask(one);
                return true;
            });
        }
        boolean isNew = !text.isEmpty() && saved.stream().noneMatch(one -> one.text().equals(text));
        if (isNew) chip(tasks, context.getString(R.string.save_task), () -> actions.saveTask(text));
    }

    private Button chip(LinearLayout row, String label, Runnable action) {
        Button chip = new Button(context, null, 0, R.style.Pill_Small);
        chip.setText(label);
        chip.setOnClickListener(ignored -> action.run());
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        place.setMarginEnd(Math.round(8 * context.getResources().getDisplayMetrics().density));
        row.addView(chip, place);
        return chip;
    }

    private void notice(int title, int text, int label, Runnable action) {
        noticeTitle.setText(title);
        noticeText.setText(text);
        noticeAction.setText(label);
        noticeAction.setOnClickListener(ignored -> action.run());
        Look.visible(notice, true);
    }

    private void tryToCall() {
        if (!ready) {
            // The reason is at the top, where it may have been scrolled away.
            notice.requestRectangleOnScreen(new Rect(0, 0, notice.getWidth(), notice.getHeight()));
            notice.announceForAccessibility(noticeTitle.getText());
            return;
        }
        String digits = People.digits(number.getText().toString());
        String what = task.getText().toString().strip();
        boolean complete = where != null || People.isComplete(digits);
        Look.visible(numberProblem, !complete);
        Look.visible(taskProblem, what.isEmpty());
        if (!complete) number.requestFocus();
        else if (what.isEmpty()) task.requestFocus();
        else if (where != null) actions.callIn(where, people.stream().filter(one -> one.id().equals(chosen)).findFirst().orElse(null), what);
        else actions.call(digits, what);
    }

    private static void whenEdited(EditText field, Runnable action) {
        field.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable text) {
                action.run();
            }
        });
    }
}
