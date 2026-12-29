package dev.aiphonecaller;

import dev.aiphonecaller.core.Core;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Asks the AI service of a finished call for its result. The core writes the question and checks the answer. */
final class Summarizer {
    private static final String OPENAI = "https://api.openai.com/v1/responses";
    private static final String GOOGLE = "https://generativelanguage.googleapis.com/v1beta/interactions";
    /** Of the answer that the core expects from Google. */
    private static final String GOOGLE_REVISION = "2026-05-20";
    private static final int CONNECT_WITHIN_MS = 10_000;
    private static final int ANSWER_WITHIN_MS = 30_000;

    private Summarizer() {}

    /** The transcript has one line for every turn. */
    static CallResult summarize(AiService service, String apiKey, String task, String transcript) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(service == AiService.GOOGLE ? GOOGLE : OPENAI).openConnection();
        try {
            connection.setConnectTimeout(CONNECT_WITHIN_MS);
            connection.setReadTimeout(ANSWER_WITHIN_MS);
            connection.setInstanceFollowRedirects(false); // the key must not go anywhere else
            connection.setRequestMethod("POST");
            if (service == AiService.GOOGLE) {
                connection.setRequestProperty("x-goog-api-key", apiKey);
                connection.setRequestProperty("Api-Revision", GOOGLE_REVISION);
            } else {
                connection.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream body = connection.getOutputStream()) {
                body.write(Core.summaryRequest(service.id, task, transcript).getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new IOException("HTTP status " + status);
            try (InputStream answer = connection.getInputStream()) {
                String checked = Core.checkSummary(service.id, new String(answer.readAllBytes(), StandardCharsets.UTF_8), transcript);
                if (checked == null) throw new IOException("no summary");
                return CallResult.parse(new JSONObject(checked));
            } catch (JSONException impossible) {
                throw new IOException(impossible);
            }
        } finally {
            connection.disconnect();
        }
    }
}
