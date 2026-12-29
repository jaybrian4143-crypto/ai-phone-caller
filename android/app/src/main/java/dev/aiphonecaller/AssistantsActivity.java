package dev.aiphonecaller;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;

import dev.aiphonecaller.core.AssistantDesk;

import java.util.List;

/** Whether assistants can reach this phone, how, and which ones are connected. */
public final class AssistantsActivity extends Page {
    private static final long REFRESH_MS = 1000;

    /** Everything the screen shows, so that it is only drawn again when something is different. */
    record Shown(boolean isOn, Assistants.State state, String address, boolean isUnreadable, List<Assistants.Assistant> connected,
                 boolean mayAsk, boolean mayRead, boolean mayGuide, List<AssistantDesk.Errand> waiting, boolean hasClaudeTask) {}

    interface Actions {
        void login(String page);

        void copy(String address);

        void disconnect(Assistants.Assistant assistant);

        void forgetAll();

        void open(AssistantDesk.Errand errand);

        void mayAsk(boolean may);

        void mayRead(boolean may);

        void mayGuide(boolean may);

        void tellAboutCalls(Assistants.Place place, boolean tell);

        /** @param afterwards whether it is about the end of calls */
        void copyWish(boolean afterwards);

        void openClaudeTask();
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    private LinearLayout below;
    private Shown shown;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.assistants));
        Switch on = toggle(content, R.id.assistants_on, R.string.assistants_on, R.string.assistants_on_text, Preferences.assistants(this));
        on.setOnCheckedChangeListener((ignored, wanted) -> {
            Assistants.get(this).turn(wanted);
            refresh();
        });
        below = new LinearLayout(this);
        below.setOrientation(LinearLayout.VERTICAL);
        content.addView(below);
        mainButton(R.string.connect_assistant, () -> startActivity(new Intent(this, ConnectActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        Assistants.get(this).tryAgain();
        refresh();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        handler.postDelayed(refresh, REFRESH_MS);
        Assistants assistants = Assistants.get(this);
        Shown now = new Shown(Preferences.assistants(this), assistants.state(), assistants.address(), assistants.isUnreadable(), assistants.connected(),
                Preferences.mayAskForCalls(this), Preferences.mayReadCalls(this), Preferences.mayGuideCalls(this), assistants.waiting(), ClaudeTask.load(this) != null);
        if (now.equals(shown)) return;
        shown = now;
        Look.visible(findViewById(R.id.bottom), canConnect(now));
        show(below, now, new Actions() {
            @Override
            public void login(String page) {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(page)));
            }

            @Override
            public void copy(String address) {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(getString(R.string.assistant_address), address));
            }

            @Override
            public void disconnect(Assistants.Assistant assistant) {
                confirm(getString(R.string.disconnect_question, assistant.name()), R.string.disconnect, () -> {
                    if (!Assistants.get(AssistantsActivity.this).disconnect(assistant.id())) tell(getString(R.string.not_disconnected, assistant.name()));
                    refresh();
                });
            }

            @Override
            public void forgetAll() {
                confirm(getString(R.string.forget_assistants_question), R.string.delete, () -> {
                    Assistants.get(AssistantsActivity.this).forgetAll();
                    refresh();
                });
            }

            @Override
            public void open(AssistantDesk.Errand errand) {
                startActivity(ApproveActivity.open(AssistantsActivity.this, errand.id()));
            }

            @Override
            public void mayAsk(boolean may) {
                Assistants.get(AssistantsActivity.this).mayAskForCalls(may);
                refresh();
            }

            @Override
            public void mayRead(boolean may) {
                if (!may) {
                    allowReading(false);
                    return;
                }
                shown = null; // until the user has confirmed, the switch goes on showing how it is
                refresh();
                confirm(getString(R.string.assistants_read_question), R.string.errand_allow_reading, () -> allowReading(true));
            }

            @Override
            public void mayGuide(boolean may) {
                Assistants.get(AssistantsActivity.this).mayGuideCalls(may);
                refresh();
            }

            @Override
            public void tellAboutCalls(Assistants.Place place, boolean tell) {
                if (!Assistants.get(AssistantsActivity.this).tellAboutCalls(place, tell)) tell(getString(R.string.not_stored));
                shown = null;
                refresh();
            }

            @Override
            public void copyWish(boolean afterwards) {
                copy(afterwards ? getString(R.string.chatgpt_wish, Assistants.CALL_ENDED, getString(R.string.remind_prompt))
                        : getString(R.string.chatgpt_wish, Assistants.CALL_STARTED, getString(R.string.supervise_prompt)));
            }

            @Override
            public void openClaudeTask() {
                startActivity(new Intent(AssistantsActivity.this, ClaudeTaskActivity.class));
            }
        });
    }

    private void allowReading(boolean may) {
        Assistants.get(this).mayReadCalls(may);
        refresh();
    }

    private static boolean canConnect(Shown now) {
        return now.isOn() && now.state().step().equals("open") && !now.address().isEmpty();
    }

    static void show(LinearLayout parent, Shown now, Actions actions) {
        Context context = parent.getContext();
        parent.removeAllViews();
        if (!now.isOn()) {
            label(parent, context.getString(R.string.assistants_off_note));
            return;
        }
        for (AssistantDesk.Errand one : now.waiting()) {
            row(parent, R.drawable.ic_phone, ApproveActivity.about(context, one), one.task(), () -> actions.open(one));
        }
        LinearLayout status = Conversations.card(context, context.getString(R.string.assistants_state), null);
        Conversations.text(status, R.style.Heading, context.getString(describe(now.state().step())), 2, 0);
        if (!now.state().problem().isEmpty()) {
            Conversations.text(status, R.style.Label, context.getString(R.string.assistants_problem, now.state().problem()), 4, R.color.attention);
        }
        if (!now.state().login().isEmpty()) button(status, R.string.login_tailscale, () -> actions.login(now.state().login()));
        parent.addView(status);
        if (!now.address().isEmpty()) {
            LinearLayout address = Conversations.card(context, context.getString(R.string.assistant_address), null);
            Conversations.text(address, R.style.Body, now.address(), 2, 0);
            button(address, R.string.copy, () -> actions.copy(now.address()));
            parent.addView(address);
        }
        label(parent, context.getString(R.string.assistants_may));
        toggle(parent, R.id.assistants_ask, R.string.assistants_ask, R.string.assistants_ask_text, now.mayAsk())
                .setOnCheckedChangeListener((ignored, wanted) -> actions.mayAsk(wanted));
        toggle(parent, R.id.assistants_read, R.string.assistants_read, R.string.assistants_read_text, now.mayRead())
                .setOnCheckedChangeListener((ignored, wanted) -> actions.mayRead(wanted));
        if (now.mayRead()) {
            toggle(parent, R.id.assistants_guide, R.string.assistants_guide, R.string.assistants_guide_text, now.mayGuide())
                    .setOnCheckedChangeListener((ignored, wanted) -> actions.mayGuide(wanted));
            LinearLayout news = Conversations.card(context, context.getString(R.string.news), context.getString(R.string.news_text));
            button(news, R.string.news_chatgpt, () -> actions.copyWish(false));
            button(news, R.string.ended_chatgpt, () -> actions.copyWish(true));
            button(news, now.hasClaudeTask() ? R.string.news_claude_on : R.string.news_claude, () -> actions.openClaudeTask());
            parent.addView(news);
        }
        if (now.isUnreadable()) {
            label(parent, context.getString(R.string.assistants_unreadable));
            quietButton(parent, R.string.delete, actions::forgetAll);
            return;
        }
        if (now.address().isEmpty()) return;
        label(parent, context.getString(now.connected().isEmpty() ? R.string.no_assistants : R.string.connected_assistants));
        for (Assistants.Assistant one : now.connected()) {
            LinearLayout card = Conversations.card(context, context.getString(R.string.connected_since, PastCallsActivity.when(context, one.since())), null);
            Conversations.text(card, R.style.Heading, one.name(), 2, 0);
            Conversations.text(card, R.style.Label, context.getString(R.string.last_seen, PastCallsActivity.when(context, one.seen())), 2, 0);
            for (Assistants.Place place : one.places()) {
                Conversations.text(card, R.style.Label, context.getString(place.afterwards() ? place.allowed() ? R.string.ended_goes : R.string.ended_wanted
                        : place.allowed() ? R.string.news_goes : R.string.news_wanted, place.host()), 6, 0);
                button(card, place.afterwards() ? place.allowed() ? R.string.ended_stop : R.string.ended_choose : place.allowed() ? R.string.news_stop : R.string.news_choose,
                         () -> actions.tellAboutCalls(place, !place.allowed()));
            }
            quietButton(card, R.string.disconnect, () -> actions.disconnect(one));
            parent.addView(card);
        }
    }

    private static void button(LinearLayout card, int label, Runnable action) {
        Button button = new Button(card.getContext(), null, 0, R.style.Pill_Small);
        button.setText(label);
        button.setOnClickListener((View ignored) -> action.run());
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        place.topMargin = Math.round(12 * card.getResources().getDisplayMetrics().density);
        card.addView(button, place);
    }

    private static int describe(String step) {
        return switch (step) {
            case "login" -> R.string.link_login;
            case "approval" -> R.string.link_approval;
            case "https" -> R.string.link_https;
            case "address" -> R.string.link_address;
            case "certificate" -> R.string.link_certificate;
            case "open" -> R.string.link_open;
            case "unreached" -> R.string.link_unreached;
            case "stopping", "stopped" -> R.string.link_stopped;
            default -> R.string.link_starting;
        };
    }
}
