package dev.aiphonecaller;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Tasks that the user gives to the AI again and again. */
final class Tasks {
    record Task(String title, String text) {}

    private final SecretFile file;

    Tasks(Context context) {
        file = new SecretFile(context, "tasks");
    }

    synchronized List<Task> all() throws IOException {
        JSONArray stored = file.read();
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < stored.length(); ++i) {
            JSONObject entry = stored.optJSONObject(i);
            tasks.add(new Task(entry.optString("title"), entry.optString("text")));
        }
        return tasks;
    }

    /** Replaces the one with the same title. */
    synchronized void save(Task task) throws IOException {
        List<Task> tasks = all();
        tasks.removeIf(old -> old.title().equals(task.title()));
        tasks.add(task);
        store(tasks);
    }

    synchronized void delete(String title) throws IOException {
        List<Task> tasks = all();
        tasks.removeIf(old -> old.title().equals(title));
        store(tasks);
    }

    private void store(List<Task> tasks) throws IOException {
        JSONArray list = new JSONArray();
        try {
            for (Task task : tasks) list.put(new JSONObject().put("title", task.title()).put("text", task.text()));
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
        file.write(list);
    }
}
