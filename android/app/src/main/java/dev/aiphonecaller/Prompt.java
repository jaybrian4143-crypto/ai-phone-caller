package dev.aiphonecaller;

import android.content.Context;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** What the AI is told before a call, and what is left of the call afterwards. */
final class Prompt {
    private Prompt() {}

    /** @param person whom the call is with, or null; the AI learns nothing about anybody else
     *  @param app the other app that the user places the call in, or null for the SIM card */
    static String forCall(Context context, People.Person person, OtherApp app, String task) throws IOException {
        StringBuilder text = about(context, R.raw.base_prompt, person);
        if (app != null) text.append('\n').append(context.getString(R.string.app_placed_prompt, app.title)).append('\n');
        String greeting = Answering.load(context).callGreeting();
        if (!greeting.isEmpty()) text.append('\n').append(context.getString(R.string.call_greeting_prompt, greeting)).append('\n');
        return text.append("\n這次的任務：\n").append(task).toString();
    }

    /** For a call that comes in.
     *  @param service the one that takes part in this call, because the caller may ask who gets their words
     *  @param app what the app is called that the call belongs to, or null for the SIM card
     *  @param readable whether the assistants of the user may read it */
    static String forAnswering(Context context, AiService service, People.Person person, Answering wanted, String app, boolean readable) throws IOException {
        String holder = context.getString(wanted.holder().isEmpty() ? R.string.holder_unnamed : R.string.holder_named, wanted.holder());
        StringBuilder text = about(context, R.raw.incoming_prompt, person);
        if (app != null) text.append('\n').append(context.getString(R.string.app_call_prompt, app)).append('\n');
        if (app != null && person != null) text.append(context.getString(R.string.app_known_prompt)).append('\n');
        return text.append('\n').append(raw(context, R.raw.privacy_notice)
                .replace("{service}", service.title).replace("{days}", String.valueOf(service.keepsDays))
                .replace("{holder}", holder).replace("{recording}", wanted.records() ? context.getString(R.string.and_recording) : "")
                .replace("{assistants}", readable ? context.getString(R.string.notice_readable) : "")).toString();
    }

    private static StringBuilder about(Context context, int role, People.Person person) throws IOException {
        StringBuilder text = new StringBuilder(raw(context, role));
        if (person != null) {
            text.append('\n').append(raw(context, R.raw.person_prompt)
                    .replace("{name}", orNone(context, person.name()))
                    .replace("{may_know}", orNone(context, person.mayKnow()))
                    .replace("{wishes}", orNone(context, person.wishes())));
        }
        return text;
    }

    /** One line for every turn. */
    static String transcript(Context context, List<LiveCall.Entry> entries) {
        StringBuilder text = new StringBuilder();
        for (LiveCall.Entry entry : entries) {
            if (entry.text().isEmpty()) continue;
            switch (entry.kind()) {
                case AI -> text.append("AI：");
                case OTHER -> text.append("對方：");
                default -> {
                    continue;
                }
            }
            text.append(entry.text().replace('\n', ' '));
            if (entry.interrupted()) text.append(context.getString(R.string.cut_off));
            text.append('\n');
        }
        return text.toString();
    }

    private static String orNone(Context context, String text) {
        return text.isBlank() ? context.getString(R.string.nothing_given) : text.strip();
    }

    static String raw(Context context, int resource) throws IOException {
        try (InputStream input = context.getResources().openRawResource(resource)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
