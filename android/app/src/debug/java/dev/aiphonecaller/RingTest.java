package dev.aiphonecaller;

import static dev.aiphonecaller.Answering.Mode.OFF;
import static dev.aiphonecaller.Answering.Mode.TRIAL;
import static dev.aiphonecaller.Answering.Mode.UNANSWERED;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.telecom.Call;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One case for every broadcast, named by the extra "case". Needs the app-op MANAGE_ONGOING_CALLS, which the
 * script sets with adb. "report" writes down what has been stored about the rings before, and what the
 * stand-in for the AI has seen of them.
 */
public final class RingTest extends BroadcastReceiver {
    private static volatile boolean turnsToVideo;
    private static final List<String> SEEN = Collections.synchronizedList(new ArrayList<>());

    /** Takes a second to get ready, and hangs up a second after it has answered. */
    private static final Ring.Attendant STAND_IN = new Ring.Attendant() {
        @Override
        public boolean prepare(Context context, Ring ring) {
            long since = SystemClock.elapsedRealtime();
            new Thread(() -> {
                try {
                    Thread.sleep(1_000);
                    boolean turn = ring.awaitTurn();
                    if (turn && turnsToVideo) {
                        TestLine.turnToVideo();
                        long end = SystemClock.elapsedRealtime() + 3_000;
                        while (!ring.isVideo() && SystemClock.elapsedRealtime() < end) Thread.sleep(20);
                        if (!ring.isVideo()) SEEN.add("attendant: FAILED, it never became a video call, so nothing is shown");
                    }
                    boolean answered = turn && ring.answer();
                    SEEN.add("attendant: turn=" + turn + " answered=" + answered + " after=" + (SystemClock.elapsedRealtime() - since));
                    if (ring.app() != null) SEEN.add("attendant: call of another app, name=" + ring.callerName().equals("小明" + "長".repeat(38)) + " number=" + ring.number().isEmpty());
                    if (!answered) return;
                    Thread.sleep(1_000);
                    SEEN.add("attendant: other call=" + CallWatch.disconnect("TC@none") + " this call=" + CallWatch.disconnect(ring.id()));
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }).start();
            return true;
        }

        @Override
        public boolean isBusy(Ring ring) {
            return false;
        }

        @Override
        public boolean hasHelper(Context context) {
            return true;
        }
    };

    @Override
    public void onReceive(Context context, Intent intent) {
        Ring.attendant = STAND_IN;
        TestLine.isVideo = "other_video".equals(intent.getStringExtra("case"));
        turnsToVideo = "other_turns".equals(intent.getStringExtra("case"));
        String which = intent.getStringExtra("case");
        Ring.phone = which.startsWith("other") ? "com.android.phone" : BuildConfig.APPLICATION_ID; // is it a call of the SIM card, or of another app
        List<String> listed = List.of("+886" + TestLine.NUMBER.substring(1));
        try {
            switch (which) {
                case "other_off" -> other(context, List.of());
                case "other_on", "other_video", "other_turns" -> other(context, List.of(BuildConfig.APPLICATION_ID));
                case "off" -> ring(context, OFF, 5, List.of(), 0, 0, 1_000);
                case "long" -> ring(context, TRIAL, 5, List.of(), 0, 0, 7_000);
                case "short" -> ring(context, TRIAL, 20, List.of(), 0, 0, 1_500);
                case "listed" -> ring(context, UNANSWERED, 5, listed, 0, 0, 1_000);
                case "late" -> ring(context, UNANSWERED, 20, listed, 1_000, 0, 2_500);
                case "answer" -> ring(context, UNANSWERED, 5, List.of(), 0, 0, 12_000);
                case "user" -> ring(context, UNANSWERED, 5, List.of(), 0, 3_000, 4_500);
                case "helper" -> ring(context, OFF, 20, List.of(), 0, 0, 18_000);
                case "app" -> ring(context, OFF, 20, List.of(), 0, 6_000, 19_000); // is answered after six seconds
                case "app_placed" -> TestLine.place(context, false, 6_000, 19_000); // the same
                case "placed" -> {
                    new Answering(OFF, 20, List.of(), 0, "", false, true, "", "", "", 4, List.of()).save(context);
                    new Thread(() -> placed(context), "placed").start();
                }
                case "all" -> {
                    new Answering(OFF, 20, List.of(), System.currentTimeMillis() + 60_000, "", false, true, "", "", "", 4, List.of()).save(context);
                    TestLine.ring(context, 0, 0, 8_000);
                }
                case "aloud" -> SoundTest.aloud = true;
                case "expired" -> {
                    new Answering(OFF, 20, List.of(), System.currentTimeMillis() - 1, "", false, true, "", "", "", 4, List.of()).save(context);
                    TestLine.ring(context, 0, 0, 1_500);
                }
                case "report" -> {
                    List<String> lines = new ArrayList<>(SEEN);
                    new RingLog(context).all().forEach(entry -> lines.add(entry.end() + " step=" + entry.step() + " rang=" + entry.rangMs()
                            + " answerAt=" + entry.answerAtMs() + " number=" + entry.number().equals(TestLine.NUMBER)));
                    Files.write(new File(context.getFilesDir(), "rings.txt").toPath(), lines);
                }
                default -> throw new IllegalArgumentException();
            }
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    /** Which of the calls that the user places are for the AI. Takes about twelve seconds. */
    private static void placed(Context context) {
        try {
            Handover late = Handover.begin(BuildConfig.APPLICATION_ID);
            boolean isNone = late.await(() -> true, 300) == null;
            late.stop();
            TestLine.place(context, false, 0, 1_000);
            placed("nothing in time, and a later call is left alone", isNone && late.await(() -> true, 1_700) == null);
            Handover elsewhere = Handover.begin("com.example.other");
            TestLine.place(context, false, 0, 1_000);
            placed("a call in another app is left alone", elsewhere.await(() -> true, 1_700) == null);
            Handover here = Handover.begin(BuildConfig.APPLICATION_ID);
            TestLine.place(context, true, 0, 1_000);
            placed("a video call is left alone", here.await(() -> true, 1_700) == null);
            TestLine.ring(context, 0, 0, 1_000);
            placed("a call that comes in is left alone", here.await(() -> true, 1_700) == null);
            TestLine.place(context, false, 0, 1_000);
            Call call = here.await(() -> true, 1_700);
            placed("a voice call is for the AI", call != null && call.getDetails().getCallDirection() == Call.Details.DIRECTION_OUTGOING);
            Thread.sleep(1_700);
            TestLine.place(context, false, 0, 1_000);
            placed("the next one is left alone again", here.await(() -> true, 1_700) == null);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private static void placed(String what, boolean isRight) {
        SEEN.add("placed: " + what + ": " + isRight);
    }

    /** Every call is to be answered at once, but this one belongs to another app. */
    private static void other(Context context, List<String> apps) throws IOException {
        new Answering(OFF, 20, List.of(), System.currentTimeMillis() + 60_000, "", false, true, "", "", "", 4, apps).save(context);
        TestLine.ring(context, 0, 0, 5_000);
    }

    private static void ring(Context context, Answering.Mode mode, int wait, List<String> never, long numberAfterMs, long takenAfterMs, long ms) throws IOException {
        new Answering(mode, wait, never, 0, "", false, true, "", "", "", 4, List.of()).save(context);
        TestLine.ring(context, numberAfterMs, takenAfterMs, ms);
    }
}
