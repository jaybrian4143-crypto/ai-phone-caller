package dev.aiphonecaller;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * A scheduled task that the user has made in Claude, with an address and a token that start it. Claude does not subscribe to events
 * itself, so this is how it is woken up for a call. The token can start this one task and nothing else.
 *
 * @param afterwards whether it is started when the call is over, to remind the user, and not when it begins, to supervise it
 */
record ClaudeTask(String address, String token, boolean afterwards) {
    private static final String ADDRESS = "https://api\\.anthropic\\.com/v1/claude_code/routines/[A-Za-z0-9_-]{4,80}/fire";
    private static final String TOKEN = "sk-ant-[A-Za-z0-9_-]{10,300}";
    /** From the page about scheduled tasks, read on 2026-12-26. */
    private static final String BETA = "experimental-cc-routine-2026-04-01";
    private static final int WITHIN_MS = 10_000;

    private static SecretFile file(Context context) {
        return new SecretFile(context, "claude-task");
    }

    /** Null when there is none, or when it cannot be read. */
    static ClaudeTask load(Context context) {
        try {
            JSONObject stored = file(context).read().optJSONObject(0);
            return stored == null ? null : new ClaudeTask(stored.optString("address"), stored.optString("token"), stored.optBoolean("afterwards"));
        } catch (IOException unreadable) {
            return null;
        }
    }

    boolean isValid() {
        return address.matches(ADDRESS) && token.matches(TOKEN);
    }

    void save(Context context) throws IOException {
        try {
            file(context).write(new JSONArray().put(new JSONObject().put("address", address).put("token", token).put("afterwards", afterwards)));
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
    }

    static void delete(Context context) {
        file(context).delete();
    }

    /** Starts it with this text. Returns the status, or 0 when there was no answer. */
    int start(String text) {
        if (!isValid()) return 0;
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setConnectTimeout(WITHIN_MS);
            connection.setReadTimeout(WITHIN_MS);
            connection.setInstanceFollowRedirects(false); // the token must not go anywhere else
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.setRequestProperty("anthropic-version", "2023-06-01");
            connection.setRequestProperty("anthropic-beta", BETA);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream body = connection.getOutputStream()) {
                body.write(new JSONObject().put("text", text).toString().getBytes(StandardCharsets.UTF_8));
            }
            return connection.getResponseCode();
        } catch (IOException | JSONException error) {
            return 0;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }
}
