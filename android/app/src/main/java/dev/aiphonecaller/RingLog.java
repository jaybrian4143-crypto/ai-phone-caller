package dev.aiphonecaller;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** How incoming calls went while the trial or the answering was on. Encrypted, and forgotten after 30 days. */
final class RingLog {
    enum End { TAKEN, DECLINED, MISSED, UNCLEAR, AI }

    /** @param number empty when the caller did not show it
     *  @param step the last decision, as in Ring
     *  @param answerAtMs when the AI would have answered; -1 if it would not have
     *  @param notReady whether its time had come, but Shizuku was not there */
    record Entry(long time, String number, long rangMs, End end, int step, long answerAtMs, boolean notReady) {}

    private static final int MOST = 500;
    /** Shared by all instances: two calls can end at the same time. */
    private static final Object LOCK = new Object();

    private static final String NAME = "rings";

    private final SecretFile file;
    /** What could not be read when there was something new to write down. */
    private final SecretFile aside;

    RingLog(Context context) {
        file = new SecretFile(context, NAME);
        aside = SecretFile.asideOf(context, NAME);
    }

    void add(Entry entry) throws IOException {
        synchronized (LOCK) {
            List<Entry> entries;
            try {
                entries = read(file);
            } catch (IOException unreadable) {
                file.setAside();
                entries = new ArrayList<>();
            }
            entries.add(0, entry);
            store(entries.subList(0, Math.min(MOST, entries.size())));
        }
    }

    /** The latest first. */
    List<Entry> all() throws IOException {
        synchronized (LOCK) {
            List<Entry> entries = read(file);
            try {
                entries.addAll(read(aside)); // they are older
            } catch (IOException stillUnreadable) {
                Log.w("AiRing", "some older entries cannot be read");
            }
            return entries;
        }
    }

    /** Leaves out what is too old. */
    private static List<Entry> read(SecretFile source) throws IOException {
        JSONArray stored = source.read();
        List<Entry> entries = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < stored.length(); ++i) {
            JSONObject one = stored.optJSONObject(i);
            if (one == null || Math.abs(now - one.optLong("time")) > PastCalls.KEEP_MS) continue;
            entries.add(new Entry(one.optLong("time"), one.optString("number"), one.optLong("rang"), End.valueOf(one.optString("end", "UNCLEAR")),
                    one.optInt("step"), one.optLong("answerAt", -1), one.optBoolean("notReady")));
        }
        return entries;
    }

    /** @param isWhole whether everything could be read; there may be more otherwise */
    record Found(List<Entry> entries, boolean isWhole) {}

    Found with(String number) {
        synchronized (LOCK) {
            List<Entry> entries = new ArrayList<>();
            boolean isWhole = true;
            for (SecretFile one : new SecretFile[] {file, aside}) {
                try {
                    entries.addAll(read(one));
                } catch (IOException unreadable) {
                    isWhole = false;
                }
            }
            entries.removeIf(entry -> !People.isSame(entry.number(), number));
            return new Found(entries, isWhole);
        }
    }

    /** Everything about one number. An exception means that something of it may be left; nothing of others is lost then. */
    void delete(String number) throws IOException {
        synchronized (LOCK) {
            List<Entry> others = read(file);
            others.removeIf(entry -> People.isSame(entry.number(), number));
            store(others);
            List<Entry> older = read(aside);
            if (older.isEmpty()) return;
            older.removeIf(entry -> People.isSame(entry.number(), number));
            others.addAll(older);
            store(others);
            aside.delete(); // the rest of it is in the new list now
        }
    }

    void purge() {
        synchronized (LOCK) {
            // Nothing in a file can be younger than the file itself.
            for (SecretFile one : new SecretFile[] {file, aside}) {
                if (System.currentTimeMillis() - one.lastWritten() > PastCalls.KEEP_MS) one.delete();
            }
            List<Entry> recent;
            try {
                recent = read(file);
            } catch (IOException unreadable) {
                return; // goes with the file, when that is too old
            }
            try {
                store(recent);
            } catch (IOException full) {
                Log.w("AiRing", "old entries could not be removed, trying again tomorrow"); // the others stay
            }
        }
    }

    void deleteAll() {
        synchronized (LOCK) {
            file.delete();
            aside.delete();
        }
    }

    private void store(List<Entry> entries) throws IOException {
        if (entries.isEmpty()) {
            file.delete();
            return;
        }
        JSONArray list = new JSONArray();
        try {
            for (Entry entry : entries) {
                list.put(new JSONObject().put("time", entry.time()).put("number", entry.number()).put("rang", entry.rangMs()).put("end", entry.end().name())
                        .put("step", entry.step()).put("answerAt", entry.answerAtMs()).put("notReady", entry.notReady()));
            }
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
        file.write(list);
    }
}
