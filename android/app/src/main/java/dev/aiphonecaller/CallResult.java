package dev.aiphonecaller;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** What came out of a call, as checked by the core.
 *  @param proven whether every number of the conclusion was said in the call */
record CallResult(String conclusion, boolean proven, List<Point> points, double cost) {
    enum Kind { ANSWER, PROMISE, OPEN }

    /** @param proven whether the quote is really in the transcript and holds every number of the detail */
    record Point(Kind kind, String title, String detail, String quote, boolean proven) {}

    static CallResult parse(JSONObject checked) {
        List<Point> points = new ArrayList<>();
        JSONArray list = checked.optJSONArray("points");
        for (int i = 0; list != null && i < list.length(); ++i) {
            JSONObject point = list.optJSONObject(i);
            Kind kind = switch (point.optString("kind")) {
                case "answer" -> Kind.ANSWER;
                case "promise" -> Kind.PROMISE;
                default -> Kind.OPEN;
            };
            points.add(new Point(kind, point.optString("title"), point.optString("detail"), point.optString("quote"), point.optBoolean("proven")));
        }
        return new CallResult(checked.optString("result"), checked.optBoolean("result_proven", true), points, checked.optDouble("cost", 0));
    }

    /** The same form as {@link #parse} takes. */
    JSONObject toJson() throws JSONException {
        JSONArray list = new JSONArray();
        for (Point point : points) {
            list.put(new JSONObject().put("kind", point.kind().name().toLowerCase(java.util.Locale.ROOT)).put("title", point.title())
                    .put("detail", point.detail()).put("quote", point.quote()).put("proven", point.proven()));
        }
        return new JSONObject().put("result", conclusion).put("result_proven", proven).put("points", list).put("cost", cost);
    }
}
