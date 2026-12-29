package dev.aiphonecaller;

import android.app.AppOpsManager;
import android.content.Context;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * What the user wants to happen with incoming calls. Kept encrypted, because it holds phone numbers.
 *
 * @param never numbers that the AI does not answer
 * @param allUntil until then the AI answers every call at once; 0 when that is off
 * @param reason why the user cannot answer during that time, as it is said in the opening
 * @param ringsAlways whether an urgent caller may break the silence of the phone, whoever it is. Otherwise only
 *                    somebody with an entry in the numbers can do that. A number can be faked, though.
 * @param records whether answered calls are recorded; the opening says so then
 * @param holder the name of the person or company that is responsible for what callers say, for those who ask
 * @param greeting what the user wants callers to hear, between who is talking and what happens to their words; both of these
 *                 have to be true and are always said. Empty for the usual one
 * @param callGreeting how the AI should begin the calls that it places, or empty
 * @param allHours how long the AI answers everything once that is switched on
 * @param apps the packages of other apps whose calls the AI answers as well, by the same rules
 */
record Answering(Mode mode, int waitSeconds, List<String> never, long allUntil, String reason, boolean ringsAlways,
                 boolean records, String holder, String greeting, String callGreeting, int allHours, List<String> apps) {
    /** TRIAL writes down what the AI would do and leaves every call alone. UNANSWERED: after the wait. */
    enum Mode { OFF, TRIAL, UNANSWERED }

    static final int SHORTEST_WAIT = 5;
    static final int LONGEST_WAIT = 60;
    static final int LONGEST_REASON = 40;
    /** The same as in core/src/errands.rs. */
    static final int LONGEST_GREETING = 150;
    /** Stands for the reason why the user does not answer. */
    private static final String SITUATION = "{狀況}";
    /** Always for a limited time, so that it is not forgotten. */
    static final int LONGEST_ALL_HOURS = 7 * 24;
    private static final int USUAL_ALL_HOURS = 4;
    static final long HOUR_MS = 60 * 60 * 1000L;
    private static final Answering OFF = new Answering(Mode.OFF, 20, List.of(), 0, "", false, true, "", "", "", USUAL_ALL_HOURS, List.of());
    private static final String CONTROL = "android:manage_ongoing_calls";

    private static SecretFile file(Context context) {
        return new SecretFile(context, "answering");
    }

    static Answering load(Context context) throws IOException {
        JSONObject stored = file(context).read().optJSONObject(0);
        if (stored == null) return OFF;
        JSONArray list = stored.optJSONArray("never");
        List<String> never = new ArrayList<>();
        for (int i = 0; list != null && i < list.length(); ++i) never.add(list.optString(i));
        JSONArray listed = stored.optJSONArray("apps");
        List<String> apps = new ArrayList<>();
        for (int i = 0; listed != null && i < listed.length(); ++i) apps.add(listed.optString(i));
        int wait = Math.max(SHORTEST_WAIT, Math.min(LONGEST_WAIT, stored.optInt("wait", OFF.waitSeconds)));
        Mode mode;
        try {
            // Before 0.17 there was only the trial.
            mode = Mode.valueOf(stored.optString("mode", stored.optBoolean("trial") ? "TRIAL" : "OFF"));
        } catch (IllegalArgumentException unknown) {
            mode = Mode.OFF;
        }
        return new Answering(mode, wait, never, stored.optLong("allUntil"), stored.optString("reason"), stored.optBoolean("ringsAlways"),
                stored.optBoolean("records", OFF.records), stored.optString("holder"),
                stored.optString("greeting"), stored.optString("callGreeting"),
                Math.max(1, Math.min(LONGEST_ALL_HOURS, stored.optInt("allHours", USUAL_ALL_HOURS))), apps);
    }

    void save(Context context) throws IOException {
        try {
            file(context).write(new JSONArray().put(new JSONObject().put("mode", mode.name()).put("wait", waitSeconds).put("never", new JSONArray(never))
                    .put("allUntil", allUntil).put("reason", reason).put("ringsAlways", ringsAlways)
                    .put("records", records).put("holder", holder).put("greeting", greeting).put("callGreeting", callGreeting)
                    .put("allHours", allHours).put("apps", new JSONArray(apps))));
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
    }

    /** Stores new settings, but only in place of those that they were made from. False when somebody else was faster. */
    static synchronized boolean replace(Context context, Answering before, Answering wanted) throws IOException {
        if (!load(context).equals(before)) return false;
        wanted.save(context);
        return true;
    }

    boolean isExcluded(String number) {
        return never.stream().anyMatch(own -> People.isSame(own, number));
    }

    /** Whether the AI answers everything right now. */
    boolean isForAll() {
        long left = allUntil - System.currentTimeMillis();
        return left > 0 && left <= allHours * HOUR_MS; // a clock that was changed must not make it last longer
    }

    /** Whether the AI answers any calls, and does not only write them down. */
    boolean isLive() {
        return isForAll() || mode == Mode.UNANSWERED;
    }

    boolean isOn() {
        return isForAll() || mode != Mode.OFF;
    }

    /** What the caller hears first. */
    String opening(Context context) {
        String why = isForAll() && !reason.isEmpty() ? reason : context.getString(R.string.opening_reason);
        String wish = (greeting.isEmpty() ? context.getString(R.string.greeting_usual) : greeting).replace(SITUATION, why);
        // The next sentence is not theirs, so theirs has to come to an end.
        String end = wish.matches("(?s).*[。！？!?.]") ? "" : "。";
        return context.getString(R.string.opening, wish + end, always(context));
    }

    /** What callers always hear at the end of the opening, because it has to be true. */
    String always(Context context) {
        return context.getString(records ? R.string.opening_recorded : R.string.opening_not_recorded);
    }

    /** @param kind "incoming" or "outgoing"; the others stay */
    Answering withGreeting(String kind, String words) {
        boolean comesIn = kind.equals("incoming");
        return new Answering(mode, waitSeconds, never, allUntil, reason, ringsAlways, records, holder, comesIn ? words : greeting, comesIn ? callGreeting : words, allHours, apps);
    }

    /** Everything that has to be spoken in advance. The usual opening is needed again once the special one is over. */
    List<String> words(Context context) {
        String usual = new Answering(mode, waitSeconds, never, 0, "", false, records, "", greeting, "", allHours, apps).opening(context);
        String refusal = context.getString(R.string.not_available);
        String now = opening(context);
        return now.equals(usual) ? List.of(usual, refusal) : List.of(now, usual, refusal);
    }

    /**
     * Takes the control of calls away again when the user has turned everything off. If Shizuku is not there at
     * that moment, this happens the next time that somebody asks. Not for the main thread.
     */
    static void giveBackControl(Context context) {
        if (!mayWatch(context)) return;
        try {
            if (settleControl(context, null)) return; // as it should be, which is usual while the AI answers calls; the helper is not needed for that
            try (HelperLink.Loan loan = HelperLink.ask(context)) {
                ICallHelper helper = loan.get();
                if (helper != null) settleControl(context, helper);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | RemoteException notNow) {
            Log.w("AiRing", "the control of calls is still there");
        }
    }

    /**
     * Sees to it that Android tells CallWatch about calls as long as the user wants calls answered, or is about to place one for the
     * AI, and no longer than that. One at a time, so that nobody takes away what somebody else has just been given.
     *
     * @return whether it is as it should be
     */
    static synchronized boolean settleControl(Context context, ICallHelper helper) throws IOException, RemoteException {
        boolean isNeeded = load(context).isOn() || CallService.needsControl();
        if (helper != null && mayWatch(context) != isNeeded) helper.allowCallControl(isNeeded);
        return mayWatch(context) == isNeeded;
    }

    /** Whether Android tells CallWatch about calls. */
    static boolean mayWatch(Context context) {
        return context.getSystemService(AppOpsManager.class).unsafeCheckOpNoThrow(CONTROL, Process.myUid(), context.getPackageName())
                == AppOpsManager.MODE_ALLOWED;
    }
}
