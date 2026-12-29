package dev.aiphonecaller;

import android.content.Context;
import android.content.Intent;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** The other apps whose calls the AI can answer, if the user wants that, or take over from the user. The helper takes no others. */
public enum OtherApp {
    LINE("jp.naver.line.android", "LINE", R.id.answering_line, R.id.person_line, R.string.apps_tried),
    MESSENGER("com.facebook.orca", "Messenger", R.id.answering_messenger, R.id.person_messenger, R.string.apps_untried),
    WHATSAPP("com.whatsapp", "WhatsApp", R.id.answering_whatsapp, R.id.person_whatsapp, R.string.apps_whatsapp);

    private static final int LONGEST_NAME = 40;
    /** Between the app and the name of the other party, see R.string.app_call_from. */
    private static final String COLON = "：";

    final String app;
    final String title;
    /** Of its switch on the screen. */
    final int id;
    /** Of the field for the name of a person in it. */
    final int nameId;
    /** What the user has to know before turning it on. */
    final int about;

    OtherApp(String app, String title, int id, int nameId, int about) {
        this.app = app;
        this.title = title;
        this.id = id;
        this.nameId = nameId;
        this.about = about;
    }

    public static Set<String> packages() {
        return Arrays.stream(values()).map(one -> one.app).collect(Collectors.toSet());
    }

    /** Its name, or the package as it is when it is not one of these. */
    static String title(String app) {
        return Arrays.stream(values()).filter(one -> one.app.equals(app)).map(one -> one.title).findFirst().orElse(app);
    }

    /** Opens it, or null when it is not on this phone. */
    Intent open(Context context) {
        return context.getPackageManager().getLaunchIntentForPackage(app);
    }

    /** Null when it is not one of these. */
    static OtherApp of(String app) {
        return Arrays.stream(values()).filter(one -> one.app.equals(app)).findFirst().orElse(null);
    }

    /** A name as an app shows it, without what does not show or turns the text around. */
    static String clean(String name) {
        String seen = name.replaceAll("\\p{C}", "").strip();
        return seen.codePointCount(0, seen.length()) <= LONGEST_NAME ? seen : seen.substring(0, seen.offsetByCodePoints(0, LONGEST_NAME));
    }

    /** How somebody with this name is written down. */
    String caller(String name) {
        return title + COLON + clean(name);
    }

    /** The name in what {@link #caller} has made, or null when that is of another app. */
    String nameIn(String caller) {
        return caller.startsWith(title + COLON) ? caller.substring(title.length() + COLON.length()) : null;
    }

    /** Whether this is the name of somebody in such an app, and not a number. */
    static boolean isCaller(String who) {
        return Arrays.stream(values()).anyMatch(one -> who.startsWith(one.title + COLON));
    }

    /** How somebody with this name is written down, for each of the apps. */
    static List<String> callers(String name) {
        return Arrays.stream(values()).map(one -> one.caller(name)).collect(Collectors.toList());
    }
}
