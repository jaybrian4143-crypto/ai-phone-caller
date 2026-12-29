package dev.aiphonecaller;

import android.content.Context;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** A copy for somebody who has asked for it: what the user has written down about them, a text for every call, the sound if there is one, and when their calls have rung. */
final class CallExport {
    private CallExport() {}

    /** @param person the entry about them, or null */
    static void write(Context context, People.Person person, List<PastCalls.PastCall> calls, List<RingLog.Entry> rings, OutputStream output) throws IOException {
        if (output == null) throw new IOException("no file");
        PastCalls store = new PastCalls(context);
        SimpleDateFormat name = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.ROOT);
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            if (person != null) add(zip, "person.txt", about(context, person).getBytes(StandardCharsets.UTF_8));
            for (PastCalls.PastCall call : calls) {
                String time = name.format(new Date(call.time()));
                StringBuilder text = new StringBuilder(time).append('\n').append(call.number()).append('\n')
                        .append(context.getString(R.string.export_service, call.service().title)).append("\n\n");
                if (call.result() != null) text.append(context.getString(R.string.result_title)).append("：").append(call.result().conclusion()).append("\n\n");
                text.append(Prompt.transcript(context, call.entries()));
                add(zip, time + ".txt", text.toString().getBytes(StandardCharsets.UTF_8));
                byte[] sound = store.loadRecording(call.time());
                if (sound != null) add(zip, time + ".m4a", sound);
            }
            if (rings.isEmpty()) return;
            StringBuilder list = new StringBuilder();
            for (RingLog.Entry ring : rings) {
                list.append(name.format(new Date(ring.time()))).append('\t').append(ring.number()).append('\t')
                        .append(AnsweringActivity.ending(context, ring)).append('\n');
            }
            add(zip, "rings.txt", list.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** All of an entry, as the user sees it before they pass it on. */
    static String about(Context context, People.Person person) {
        StringBuilder text = new StringBuilder();
        line(text, context.getString(R.string.name_label), person.name());
        line(text, context.getString(R.string.numbers_label), String.join("、", person.numbers()));
        person.callers().forEach(caller -> text.append(caller).append('\n')); // the app is in front already
        line(text, context.getString(R.string.may_know_label), person.mayKnow());
        line(text, context.getString(R.string.wishes_label), person.wishes());
        return text.toString().strip();
    }

    private static void line(StringBuilder text, String label, String content) {
        if (!content.isBlank()) text.append(label).append("：").append(content).append('\n');
    }

    private static void add(ZipOutputStream zip, String name, byte[] content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }
}
