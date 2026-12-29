package dev.aiphonecaller;

import android.content.Intent;
import android.os.Bundle;

import java.io.IOException;

/** One finished call: its result and everything that was said. */
public final class PastCallActivity extends Page {
    static final String TIME = "time";

    private RecordingCard recording;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        long time = getIntent().getLongExtra(TIME, 0);
        PastCalls store = new PastCalls(this);
        PastCalls.PastCall call = store.load(time);
        if (call == null) {
            title(getString(R.string.all_calls));
            label(content, getString(R.string.call_gone));
            return;
        }
        title(Look.phoneNumber(call.who()));
        label(content, PastCallsActivity.when(this, time) + "\u3000" + getString(R.string.stage_ended_after, Look.duration(call.talkMs()))
                + "\u3000" + Look.price(this, call.cost()));
        if (call.asked() != null) label(content, getString(R.string.asked_by, call.asked().by()));
        if (call.readable()) label(content, getString(R.string.call_readable));
        if (call.result() != null) content.addView(Conversations.result(this, call.result()));
        if (store.hasRecording(time)) {
            recording = new RecordingCard(this, time);
            quietButton(recording.view, R.string.delete_recording, () -> confirm(getString(R.string.delete_recording_question), R.string.delete, () -> {
                recording.stop();
                store.deleteRecording(time);
                content.removeView(recording.view);
            }));
            content.addView(recording.view);
        }
        if (!call.incoming()) content.addView(Conversations.card(this, getString(R.string.task_given), call.task()));
        for (LiveCall.Entry entry : call.entries()) content.addView(Conversations.line(this, entry));
        String who = call.number().isEmpty() ? call.who() : call.number();
        if (!call.number().isEmpty() || OtherApp.isCaller(who)) quietButton(content, R.string.person_of_call, () -> openPerson(who));
        quietButton(content, R.string.delete_call, () -> confirm(getString(R.string.delete_call_question), R.string.delete, () -> {
            store.delete(time);
            finish();
        }));
    }

    /** The easiest way to an entry for somebody in another app: the name is written here exactly as the app shows it. */
    private void openPerson(String who) {
        try {
            People.Person known = new People(this).find(who);
            Intent open = new Intent(this, PersonActivity.class);
            if (known != null) open.putExtra(PersonActivity.ID, known.id());
            else PersonActivity.prepareNew(who);
            startActivity(open);
        } catch (IOException unreadable) {
            tell(getString(R.string.not_loaded));
        }
    }

    @Override
    protected void onStop() {
        if (recording != null) recording.stop();
        super.onStop();
    }
}
