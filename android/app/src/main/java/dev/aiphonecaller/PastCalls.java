package dev.aiphonecaller;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Finished calls with their results, one encrypted file each. All of them disappear after 30 days. */
final class PastCalls {
    static final long KEEP_MS = 30L * 24 * 60 * 60 * 1000;
    private static final String PREFIX = "call-";
    private static final String RECORDING = "recording-";

    /** @param incoming whether the AI has answered it
     *  @param result null when there is none
     *  @param urgent whether the caller wanted to be put through to the user
     *  @param readable whether assistants may read it; not if that was switched off when the call began, because the other
     *                  party was told something else then
     *  @param asked the request of an assistant that this call has come from, or null
     *  @param service who has got the words */
    record PastCall(long time, boolean incoming, String who, String number, String task, long talkMs, double cost, CallResult result,
                    List<LiveCall.Entry> entries, boolean urgent, boolean readable, Asked asked, AiService service) {}

    /** @param assistant its connection
     *  @param by what it is called
     *  @param outcome how the call went, in words for the assistant and without anything that was said */
    record Asked(String errand, String assistant, String by, String outcome) {}

    private final Context context;

    PastCalls(Context context) {
        this.context = context;
    }

    void save(PastCall call) throws IOException {
        try {
            JSONArray entries = new JSONArray();
            for (LiveCall.Entry entry : call.entries()) {
                entries.put(new JSONObject().put("kind", entry.kind().name()).put("text", entry.text()).put("interrupted", entry.interrupted()));
            }
            JSONObject stored = new JSONObject().put("time", call.time()).put("who", call.who()).put("number", call.number()).put("task", call.task())
                    .put("talkMs", call.talkMs()).put("cost", call.cost()).put("incoming", call.incoming()).put("entries", entries)
                    .put("urgent", call.urgent()).put("readable", call.readable()).put("service", call.service().id);
            if (call.asked() != null) {
                stored.put("asked", new JSONObject().put("errand", call.asked().errand()).put("assistant", call.asked().assistant()).put("by", call.asked().by())
                        .put("outcome", call.asked().outcome()));
            }
            if (call.result() != null) stored.put("result", call.result().toJson());
            new SecretFile(context, PREFIX + call.time()).write(new JSONArray().put(stored));
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
    }

    /** The latest first. Calls that cannot be read are left out. */
    List<PastCall> all() {
        purge();
        List<PastCall> calls = new ArrayList<>();
        for (long time : times()) {
            PastCall call = load(time);
            if (call != null) calls.add(call);
        }
        calls.sort(Comparator.comparingLong(PastCall::time).reversed());
        return calls;
    }

    /** Null when there is no such call any more. */
    PastCall load(long time) {
        if (isOver(time)) return null; // it goes with the next cleaning up
        try {
            JSONObject stored = new SecretFile(context, PREFIX + time).read().optJSONObject(0);
            if (stored == null) return null;
            List<LiveCall.Entry> entries = new ArrayList<>();
            JSONArray list = stored.getJSONArray("entries");
            for (int i = 0; i < list.length(); ++i) {
                JSONObject entry = list.getJSONObject(i);
                entries.add(new LiveCall.Entry(LiveCall.Kind.valueOf(entry.getString("kind")), "", entry.getString("text"), entry.optBoolean("interrupted")));
            }
            JSONObject result = stored.optJSONObject("result");
            JSONObject asked = stored.optJSONObject("asked");
            return new PastCall(time, stored.optBoolean("incoming"), stored.getString("who"), stored.getString("number"), stored.getString("task"), stored.getLong("talkMs"),
                    stored.getDouble("cost"), result == null ? null : CallResult.parse(result), entries,
                    stored.optBoolean("urgent"), stored.optBoolean("readable"),
                    asked == null ? null : new Asked(asked.optString("errand"), asked.optString("assistant"), asked.optString("by"), asked.optString("outcome")),
                    AiService.named(stored.optString("service")));
        } catch (IOException | JSONException | IllegalArgumentException unreadable) {
            return null;
        }
    }

    void delete(long time) {
        new SecretFile(context, PREFIX + time).delete();
        deleteRecording(time);
    }

    /** The sound of the call that was saved with this time. */
    void saveRecording(long time, byte[] sound) throws IOException {
        new SecretFile(context, RECORDING + time).writeBytes(sound);
    }

    boolean hasRecording(long time) {
        return new SecretFile(context, RECORDING + time).lastWritten() != 0;
    }

    /** Null when there is none. */
    byte[] loadRecording(long time) throws IOException {
        return new SecretFile(context, RECORDING + time).readBytes();
    }

    void deleteRecording(long time) {
        new SecretFile(context, RECORDING + time).delete();
    }

    void deleteAll() {
        times().forEach(this::delete);
    }

    /** The age is in the name of the file, so that even one that cannot be read any more goes away. */
    void purge() {
        for (long time : times()) {
            if (isOver(time)) delete(time);
        }
    }

    private static boolean isOver(long time) {
        long now = System.currentTimeMillis();
        return now - time > KEEP_MS || time > now + KEEP_MS;
    }

    private List<Long> times() {
        // A write that was cut off leaves only a file with an ending behind, which has to disappear as well.
        Set<Long> times = new TreeSet<>();
        String[] names = context.getNoBackupFilesDir().list((folder, name) -> name.matches("(" + PREFIX + "|" + RECORDING + ")[0-9]{1,18}(\\.new|\\.bak)?"));
        for (int i = 0; names != null && i < names.length; ++i) times.add(Long.parseLong(names[i].replaceAll("[^0-9]", "")));
        return new ArrayList<>(times);
    }
}
