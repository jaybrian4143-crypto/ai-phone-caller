package dev.aiphonecaller.helper;

import android.content.Context;
import android.media.AudioManager;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import dev.aiphonecaller.ICallHelper;
import dev.aiphonecaller.SoundTest;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the helper with the shell identity, but without Shizuku and the app, while the line inside the phone
 * rings. Shows that a ringing call is claimed with the microphone off, and that a call which the app has not
 * answered is left alone in every case. Started by ring-test.sh.
 */
public final class HelperTest {
    public static void main(String[] arguments) throws Exception {
        Looper.prepareMainLooper();
        Object thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
        Context system = (Context) thread.getClass().getMethod("getSystemContext").invoke(thread);
        AudioManager audio = CallAudio.manager(new ShellContext(system));
        boolean before = audio.isMicrophoneMute();
        CallHelper helper = new CallHelper(system);
        if (arguments.length > 0) {
            holdApp(helper, arguments[0], arguments.length > 1 ? arguments[1] : "");
            System.exit(0);
        }
        try {
            Matcher ringing = Pattern.compile("\\[Call id=(TC@\\d+), state=RINGING").matcher(list());
            if (!ringing.find()) throw new IllegalStateException("nothing rings");
            String id = ringing.group(1);

            check("another id is refused", !helper.claimRinging(1, "TC@none") && !audio.isMicrophoneMute());
            check("claimed, microphone off", helper.claimRinging(2, id) && audio.isMicrophoneMute() && id.equals(helper.getCall(2)));
            check("only one claim", !helper.claimRinging(3, id));
            audio.setMicrophoneMute(false); // as Telecom does when a call is answered
            Thread.sleep(100);
            check("microphone off again at once", audio.isMicrophoneMute());
            check("hanging up leaves it ringing", helper.hangUp(2) && rings(id) && !audio.isMicrophoneMute() && helper.getOutcome(2) == ICallHelper.HANDED_OVER);
            Thread.sleep(300);
            check("a cancelled request cannot claim", !helper.claimRinging(2, id) && !audio.isMicrophoneMute());

            check("claimed again", helper.claimRinging(4, id) && audio.isMicrophoneMute());
            helper.release(4);
            check("released, microphone on", rings(id) && !audio.isMicrophoneMute());
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor[] other = ParcelFileDescriptor.createPipe();
            helper.joinCall(4, pipe[1], other[0], 10);
            check("a released call cannot be joined", !pipe[1].getFileDescriptor().valid() && rings(id));

            Thread.sleep(300);
            check("claimed a third time", helper.claimRinging(5, id) && audio.isMicrophoneMute());
            Thread.sleep(11_000);
            check("without an answer it is given back", rings(id) && !audio.isMicrophoneMute() && helper.getOutcome(5) == ICallHelper.HANDED_OVER);
        } finally {
            audio.setMicrophoneMute(before);
        }
        System.exit(0);
    }

    /** The preview rings and plays like another app, see sound-test.sh. */
    private static void holdApp(CallHelper helper, String app, String how) throws Exception {
        boolean userTakesOver = how.equals("takes_over");
        boolean isPlaced = how.equals("placed"); // by the user, and the app plays and records already
        Matcher waiting = Pattern.compile("\\[Call id=(TC@\\d+), state=" + (isPlaced ? "(?:DIALING|CONNECTING)" : "RINGING")).matcher(list());
        if (!waiting.find()) throw new IllegalStateException("no call is waiting");
        String id = waiting.group(1);
        ParcelFileDescriptor[] fromCall = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor[] toCall = ParcelFileDescriptor.createPipe();
        if (isPlaced) {
            check("an app that it does not know is refused", !take(helper, 1, id, "com.example.other"));
            check("another call is refused", !take(helper, 2, "TC@none", app));
            check("a call that is being placed does not ring", !helper.claimAppCall(3, id, app));
            check("the call is still there", list().contains("[Call id=" + id + ", state=DIALING"));
            check("taken over", helper.takeAppCall(4, id, app, fromCall[1], toCall[0], 20) && id.equals(helper.getCall(4)));
        } else {
            check("an app that it does not know is refused", !helper.claimAppCall(1, id, "com.example.other"));
            check("a call of an app is not one of the phone", !helper.claimAppCall(2, "TC@none", app));
            check("a call that rings cannot be taken over like one that is placed", !take(helper, 3, id, app));
            check("claimed with its sound", helper.claimAppCall(4, id, app));
            for (int i = 0; !list().contains("[Call id=" + id + ", state=ACTIVE"); ++i) {
                if (i > 200) {
                    helper.release(4);
                    throw new IllegalStateException("the call was not answered");
                }
                Thread.sleep(50);
            }
            helper.joinCall(4, fromCall[1], toCall[0], 20);
        }
        java.io.OutputStream speak = new ParcelFileDescriptor.AutoCloseOutputStream(toCall[1]);
        java.io.InputStream listen = new ParcelFileDescriptor.AutoCloseInputStream(fromCall[0]);
        byte[] ours = bytes(SoundTest.tone(SoundTest.OURS, 6_000, 480, 24_000));
        byte[] frame = new byte[960];
        double strongest = 0;
        int video = 0;
        int frames = 0;
        int heard = 0;
        boolean carried = false;
        for (int i = 0; i < (userTakesOver ? 100 : how.equals("aloud") ? 400 : 200) && listen.readNBytes(frame, 0, frame.length) == frame.length; ++i) {
            try {
                speak.write(ours); // at the pace of the call, as the app does
            } catch (java.io.IOException over) {
                break;
            }
            if (++frames == 50 && how.equals("aloud")) {
                carried = strongest > 0.9 * SoundTest.THEIR_HEIGHT && !helper.getLog().contains("WARNING"); // all is well, so now it may go wrong
                new ProcessBuilder("am", "broadcast", "-f", "32", "-n", app + "/dev.aiphonecaller.RingTest", "--es", "case", "aloud")
                        .redirectErrorStream(true).redirectOutput(new java.io.File("/dev/null")).start();
            }
            double theirs = SoundTest.strength(shorts(frame), SoundTest.THEIRS, 24_000);
            strongest = Math.max(strongest, theirs);
            if (theirs > 0.5 * SoundTest.THEIR_HEIGHT) ++heard;
            video += SoundTest.videoIn(shorts(frame)); // in every frame, also when the call itself is not heard
        }
        System.out.printf("helper: tone of the app %.0f of %d%n", strongest, SoundTest.THEIR_HEIGHT);
        System.out.printf("helper: signs of the video %d, from %d on it is heard; the app heard in %d of %d frames%n", video, SoundTest.IS_VIDEO, heard, frames);
        check("nothing of the video is heard", heard > 25 && video < SoundTest.IS_VIDEO);
        if (how.equals("aloud")) {
            check("the call was carried before", carried);
            check("played aloud, the call ends by itself", frames < 400 && helper.getLog().contains("WARNING: the other app plays the call aloud"));
            for (int i = 0; i < 100 && list().contains("[Call id=" + id + ", state=ACTIVE"); ++i) Thread.sleep(100);
            check("the line is clear", !list().contains("[Call id=" + id + ", state=ACTIVE") && helper.getOutcome(4) == ICallHelper.SOUND_FAILED);
            System.out.print(helper.getLog().replaceAll("(?m)^", "helper log: "));
            return;
        }
        if (userTakesOver) {
            helper.release(4);
            check("the call goes on with the user", list().contains("[Call id=" + id + ", state=ACTIVE") && helper.getOutcome(4) == ICallHelper.HANDED_OVER);
            System.out.print(helper.getLog().replaceAll("(?m)^", "helper log: "));
            Thread.sleep(4_000); // the process has to stay, or its end would give the sound back
            return;
        }
        long begun = System.currentTimeMillis();
        boolean isOver = helper.hangUp(4); // nobody tells the app to end the call, so it has to be stopped
        check("the line is clear in any case", isOver && !list().contains("[Call id=" + id + ", state=ACTIVE"));
        System.out.println("helper: after ms " + (System.currentTimeMillis() - begun));
        System.out.print(helper.getLog().replaceAll("(?m)^", "helper log: "));
    }

    /** With pipes of its own, because they are closed when it is refused. */
    private static boolean take(CallHelper helper, long request, String id, String app) throws java.io.IOException {
        ParcelFileDescriptor[] one = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor[] other = ParcelFileDescriptor.createPipe();
        return helper.takeAppCall(request, id, app, one[1], other[0], 20) || one[1].getFileDescriptor().valid();
    }

    private static byte[] bytes(short[] samples) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(samples.length * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.asShortBuffer().put(samples);
        return buffer.array();
    }

    private static short[] shorts(byte[] frame) {
        short[] samples = new short[frame.length / 2];
        java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
        return samples;
    }

    private static String list() {
        return new String(PhoneCalls.list(), StandardCharsets.UTF_8);
    }

    private static boolean rings(String id) {
        return list().contains("[Call id=" + id + ", state=RINGING");
    }

    private static void check(String what, boolean isRight) {
        System.out.println("helper: " + what + ": " + isRight);
    }
}
