package dev.aiphonecaller;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;

import dev.aiphonecaller.core.AssistantDesk;

import java.io.IOException;
import java.security.GeneralSecurityException;

/**
 * What an assistant has asked for. For a call: the real digits, the whole task and who asks; the fingerprint allows this one.
 * For another opening: the words before and after. What is dialed or stored then comes from {@link Assistants#approve}, not from this screen or from the intent that has opened it.
 */
public final class ApproveActivity extends Page {
    private static final String ID = "id";

    private AssistantDesk.Errand errand;
    /** The end of a long task is below the button, and nobody should allow what they have not seen. */
    private boolean hasSeenAll;

    /** The action makes every request an intent of its own, so that one notification cannot open the request of another. */
    static Intent open(Context context, String id) {
        return new Intent(context, ApproveActivity.class).setAction(id).putExtra(ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String id = getIntent().getStringExtra(ID);
        errand = Assistants.get(this).waiting().stream().filter(one -> one.id().equals(id)).findFirst().orElse(null);
        title(getString(errand == null || errand.isCall() ? R.string.errand_page : R.string.greeting_page));
        if (errand == null) {
            label(content, getString(R.string.errand_over));
            return;
        }
        HelperLink.start(this);
        if (errand.isCall()) {
            show(content, errand);
        } else {
            try {
                show(content, errand, Answering.load(this));
            } catch (IOException unreadable) {
                label(content, getString(R.string.not_loaded));
                return;
            }
        }
        quietButton(content, R.string.errand_deny, () -> {
            Assistants.get(this).deny(errand.id());
            finish();
        });
        View scroll = (View) content.getParent();
        mainButton(R.string.errand_read_on, () -> scroll.scrollBy(0, scroll.getHeight() / 2));
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> lookForEnd(view));
        scroll.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> view.post(() -> lookForEnd(view)));
    }

    private void lookForEnd(View scroll) {
        if (hasSeenAll || scroll.getHeight() == 0 || scroll.canScrollVertically(1)) return;
        hasSeenAll = true;
        mainButton(errand.isCall() ? R.string.errand_allow : R.string.greeting_use, errand.isCall() ? this::allow : this::use);
    }

    /** What it is about, in one line. */
    static String about(Context context, AssistantDesk.Errand errand) {
        if (!errand.isCall()) return context.getString(R.string.greeting_title, errand.by());
        return context.getString(R.string.errand_title, errand.by(), errand.person().isEmpty() ? digits(errand.number()) : errand.person());
    }

    static void show(LinearLayout parent, AssistantDesk.Errand errand) {
        Context context = parent.getContext();
        LinearLayout number = Conversations.card(context, context.getString(R.string.errand_number), null);
        Conversations.text(number, R.style.Heading, digits(errand.number()), 2, 0);
        Conversations.text(number, R.style.Label, errand.person().isEmpty() ? context.getString(R.string.errand_unknown) : context.getString(R.string.errand_known, errand.person()), 2, 0);
        if (errand.costly()) Conversations.text(number, R.style.Label, context.getString(R.string.errand_costly), 4, R.color.attention);
        parent.addView(number);
        parent.addView(Conversations.card(context, context.getString(R.string.errand_task), errand.task()));
        label(parent, context.getString(R.string.errand_note, errand.by(), PastCallsActivity.when(context, errand.ends()), AiService.chosen(context).title));
    }

    /** The words for the opening as they are now, as they would be, and what stays in any case. */
    static void show(LinearLayout parent, AssistantDesk.Errand errand, Answering now) {
        Context context = parent.getContext();
        boolean comesIn = errand.kind().equals("incoming");
        String before = comesIn ? now.greeting().isEmpty() ? context.getString(R.string.greeting_usual) : now.greeting()
                : now.callGreeting().isEmpty() ? context.getString(R.string.nothing_given) : now.callGreeting();
        parent.addView(Conversations.card(context, context.getString(comesIn ? R.string.greeting_new : R.string.call_greeting_new), errand.task()));
        parent.addView(Conversations.card(context, context.getString(R.string.greeting_before), before));
        if (comesIn) label(parent, context.getString(R.string.greeting_fixed, now.always(context)));
        label(parent, context.getString(R.string.greeting_note, errand.by(), PastCallsActivity.when(context, errand.ends())));
    }

    /** Callers may hear it from now on, so it is spoken first; until that has worked the one before stays. */
    private void use() {
        Assistants assistants = Assistants.get(this);
        AssistantDesk.Errand allowed = assistants.approve(errand.id());
        if (allowed == null) {
            tell(getString(R.string.greeting_over));
            return;
        }
        Button button = findViewById(R.id.main);
        button.setEnabled(false);
        button.setText(R.string.preparing_words);
        new Thread(() -> {
            String problem = null;
            AiService service = AiService.chosen(this);
            try {
                Answering before;
                Answering wanted;
                do { // once more if the user has changed something else in the meantime
                    before = Answering.load(this);
                    wanted = before.withGreeting(allowed.kind(), allowed.task());
                    if (wanted.isLive()) Recitals.prepare(this, service, service.vault(this).load(), wanted.words(this));
                } while (!Answering.replace(this, before, wanted));
                assistants.settle(allowed.id(), "The user has taken it over. It is used from now on.", 0);
            } catch (IOException | GeneralSecurityException | RuntimeException error) {
                assistants.giveBack(allowed.id());
                problem = CallService.explain(this, service, error.getMessage() == null ? "" : error.getMessage());
            }
            String told = problem;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (told == null) {
                    finish();
                    return;
                }
                button.setEnabled(true);
                button.setText(R.string.greeting_use);
                tell(getString(R.string.greeting_failed, told));
            });
        }, "greeting").start();
    }

    /** With gaps, but only if these change nothing: what is shown here is what the user allows. */
    static String digits(String number) {
        String spaced = Look.phoneNumber(number);
        return People.digits(spaced).equals(number) ? spaced : number;
    }

    private void allow() {
        if (!HelperLink.state(this).isReady() || !AiService.chosen(this).vault(this).hasKey()) {
            tell(getString(R.string.errand_not_ready));
            return;
        }
        withFingerprint(getString(R.string.errand_allow_title, digits(errand.number())), getString(R.string.errand_asked_by, errand.by()), errand.task(), this::call);
    }

    private void call() {
        if (isFinishing() || isDestroyed()) return; // the user has left, so nobody is dialed; the request goes on waiting
        Assistants assistants = Assistants.get(this);
        AssistantDesk.Errand allowed = assistants.approve(errand.id());
        if (allowed == null) {
            tell(getString(R.string.errand_over));
        } else if (CallService.start(this, allowed)) {
            startActivity(new Intent(this, MainActivity.class));
            finish();
        } else {
            assistants.giveBack(allowed.id());
            tell(getString(R.string.start_refused));
        }
    }
}
