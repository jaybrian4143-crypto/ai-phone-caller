package dev.aiphonecaller;

import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * What the screen shows of the current or the last call. Filled by the call service, read by the
 * screen. Lives in memory only, and is forgotten when the user leaves the finished call.
 */
final class LiveCall {
    /** CHOOSING: the user is going to place the call in another app. */
    enum Stage { NONE, CONNECTING, CHOOSING, CALLING, TALKING, ENDED }

    /** GUIDE is what an assistant has told the AI, in its own words. It can repeat what the other party has said. */
    enum Kind { AI, OTHER, NOTE, PROBLEM, GUIDE }

    /** How far the result of the call is. */
    enum Outcome { NONE, WORKING, READY, FAILED }

    /** @param item what was said, as the core names it; empty for notes
     *  @param text empty as long as the words of the other party are not written down */
    record Entry(Kind kind, String item, String text, boolean interrupted) {}

    /** @param id differs from call to call
     *  @param talkMs how long the two have been talking; 0 before the answer
     *  @param version grows with every change of the entries and of the stage
     *  @param canBeTaken whether the user can take the call over
     *  @param urgent why the caller needs the user right now; null when they do not */
    record Snapshot(int id, Stage stage, boolean canBeTaken, String urgent, String who, long talkMs, List<Entry> entries, int version, double cost, int heard, int spoken,
                    Outcome outcome, CallResult result) {}

    /** @param number stays the same however the entry changes
     *  @param changed the version that has changed it last */
    record Row(int number, int changed, Entry entry) {}

    /** What is new for somebody who follows the call.
     *  @param call which one, see {@link #begin}
     *  @param isNew whether nothing of this call has been asked for before
     *  @param version to ask with the next time */
    record News(String call, boolean isNew, int version, Stage stage, List<Row> rows) {}

    private static final List<Row> ROWS = new ArrayList<>();
    private static int lastNumber;
    private static String key = "";
    private static int firstVersion;
    private static int id;
    private static int version;
    private static Stage stage = Stage.NONE;
    private static String who = "";
    private static boolean canBeTaken;
    private static String urgent;
    private static long answeredAt;
    private static long endedAt;
    private static double cost;
    private static Outcome outcome = Outcome.NONE;
    private static CallResult result;
    private static volatile int heard;
    private static volatile int spoken;

    private LiveCall() {}

    /** @param mayTakeOver whether the user can go on with it themself
     *  @return tells this call from every other one, also from those before a restart of the app */
    static synchronized String begin(String name, boolean mayTakeOver) {
        clear();
        ++id;
        key = UUID.randomUUID().toString().substring(0, 13);
        firstVersion = version;
        who = name;
        canBeTaken = mayTakeOver;
        stage = Stage.CONNECTING;
        changed();
        return key;
    }

    /** Whoever follows the call hears of it. Every change of an entry has the new version. */
    private static int changed() {
        LiveCall.class.notifyAll();
        return ++version;
    }

    private static Row row(Entry entry) {
        return new Row(++lastNumber, changed(), entry);
    }

    private static void change(int place, Entry entry) {
        ROWS.set(place, new Row(ROWS.get(place).number(), changed(), entry));
    }

    /** What has changed since that version. Waits until there is something, but not longer than so many ms, and not once the call is over. */
    static synchronized News follow(int since, long longestMs) throws InterruptedException {
        int from = since > version ? 0 : since; // from before a restart of the app
        long until = SystemClock.elapsedRealtime() + longestMs;
        for (long left = longestMs; version <= from && left > 0 && stage != Stage.NONE && stage != Stage.ENDED; left = until - SystemClock.elapsedRealtime()) {
            LiveCall.class.wait(left);
        }
        return new News(key, from <= firstVersion, version, stage, ROWS.stream().filter(row -> row.changed() > from).toList());
    }

    static synchronized void choosing() {
        stage = Stage.CHOOSING;
        changed();
    }

    /** Whom the call is with is known later than the call. */
    static synchronized void rename(String name) {
        if (name.equals(who)) return;
        who = name;
        changed();
    }

    static synchronized void calling() {
        stage = Stage.CALLING;
        changed();
    }

    static synchronized void answered() {
        stage = Stage.TALKING;
        answeredAt = SystemClock.elapsedRealtime();
        changed();
    }

    /** Null once the phone has stopped ringing for the user. */
    static synchronized void urgent(String reason) {
        urgent = reason;
    }

    /** The talking is over; the length of the call no longer grows. */
    static synchronized void hungUp() {
        if (endedAt == 0) endedAt = SystemClock.elapsedRealtime();
        heard = 0;
        spoken = 0;
        urgent = null;
    }

    static synchronized void ended() {
        if (stage == Stage.NONE) return;
        hungUp();
        stage = Stage.ENDED;
        changed();
    }

    static synchronized void note(Kind kind, String text) {
        ROWS.add(row(new Entry(kind, "", text.strip(), false)));
    }

    /** Somebody has said something. The words may come later, and not in the order of speaking. */
    static synchronized void said(Kind kind, String item, String text) {
        int place = find(item);
        if (place < 0) ROWS.add(row(new Entry(kind, item, text, false)));
        else change(place, new Entry(kind, item, text, ROWS.get(place).entry().interrupted()));
    }

    static synchronized void interrupted(String item) {
        int place = find(item);
        // The words of the AI often come before the interruption, but not always.
        if (place < 0) ROWS.add(Math.max(0, ROWS.size() - 1), row(new Entry(Kind.AI, item, "", true)));
        else change(place, new Entry(Kind.AI, item, ROWS.get(place).entry().text(), true));
    }

    /** Leaves out what turned out to be noise. */
    static synchronized void dropSilent() {
        if (ROWS.removeIf(row -> !row.entry().item().isEmpty() && row.entry().text().isEmpty())) changed();
    }

    /** Only what the app itself has noted stays. */
    static synchronized void forgetWords(String why) {
        ROWS.removeIf(row -> row.entry().kind() == Kind.AI || row.entry().kind() == Kind.OTHER || row.entry().kind() == Kind.GUIDE);
        note(Kind.NOTE, why);
    }

    static synchronized void cost(double dollars) {
        cost = dollars;
    }

    static synchronized void outcome(Outcome state, CallResult found) {
        if (stage != Stage.ENDED) return; // the user has left the call already
        outcome = state;
        result = found;
        if (found != null) cost += found.cost();
    }

    /** Loudness in percent. Comes fifty times a second. */
    static void levels(int fromOtherParty, int fromAi) {
        heard = fromOtherParty;
        spoken = fromAi;
    }

    /** Does nothing during a call. */
    static synchronized void dismiss() {
        if (stage == Stage.ENDED) clear();
    }

    static synchronized Snapshot snapshot() {
        long talk = answeredAt == 0 ? 0 : (endedAt != 0 ? endedAt : SystemClock.elapsedRealtime()) - answeredAt;
        return new Snapshot(id, stage, canBeTaken, urgent, who, talk, ROWS.stream().map(Row::entry).toList(), version, cost, heard, spoken, outcome, result);
    }

    private static int find(String item) {
        for (int i = ROWS.size() - 1; i >= 0; --i) {
            if (ROWS.get(i).entry().item().equals(item) && !item.isEmpty()) return i;
        }
        return -1;
    }

    private static void clear() {
        ROWS.clear();
        stage = Stage.NONE;
        changed();
        who = "";
        canBeTaken = false;
        urgent = null;
        answeredAt = 0;
        endedAt = 0;
        cost = 0;
        outcome = Outcome.NONE;
        result = null;
    }
}
