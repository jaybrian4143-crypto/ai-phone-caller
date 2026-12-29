package dev.aiphonecaller;

import android.content.Context;
import android.content.SharedPreferences;

/** Choices of the user. Nothing secret. */
final class Preferences {
    private static final String KEEP_CALLS = "keep_calls";
    private static final String SERVICE = "ai_service";

    private static final String ASSISTANTS = "assistants";
    private static final String ASSISTANTS_ASK = "assistants_ask";
    /** Has another name whenever assistants get to see more than the user has agreed to. Since 0.33 the notes about a number. */
    private static final String ASSISTANTS_READ = "assistants_read_with_notes";
    private static final String ASSISTANTS_GUIDE = "assistants_guide";

    private static final String DEBUGS_ON_DEMAND = "debugs_on_demand";
    /** Has another name since 0.50, which has made a new key. */
    private static final String DEBUGGING_KEY_KNOWN = "debugging_key2_known";
    private static final String PORT_OPENED_IN = "port_opened_in";
    private static final String BORROWED_AT = "debugging_borrowed_at";
    private static final String BORROWED_IN = "debugging_borrowed_in";
    private static final String WIRELESS_BORROWED = "wireless_borrowed";

    private Preferences() {}

    /** Whether debugging is only switched on while the AI needs its helper. Otherwise the user keeps it on, and Shizuku running. */
    static boolean debugsOnDemand(Context context) {
        return store(context).getBoolean(DEBUGS_ON_DEMAND, false);
    }

    static void debugsOnDemand(Context context, boolean on) {
        store(context).edit().putBoolean(DEBUGS_ON_DEMAND, on).commit();
    }

    /** Whether the user has allowed the key of the app before. They can take that back in the developer options, which the app does not hear of. */
    static boolean knowsDebuggingKey(Context context) {
        return store(context).getBoolean(DEBUGGING_KEY_KNOWN, false);
    }

    static void knowsDebuggingKey(Context context, boolean known) {
        store(context).edit().putBoolean(DEBUGGING_KEY_KNOWN, known).apply();
    }

    /** The number of the start of the phone since which the port of the debugging service is open, or -1. */
    static int portOpenedIn(Context context) {
        return store(context).getInt(PORT_OPENED_IN, -1);
    }

    static void portOpenedIn(Context context, int boot) {
        store(context).edit().putInt(PORT_OPENED_IN, boot).apply();
    }

    /** Whether the app has switched debugging on and not off again yet. Written down at once, because the app may end at any time. */
    static boolean isDebuggingBorrowed(Context context) {
        return store(context).contains(BORROWED_AT);
    }

    static long debuggingBorrowedAt(Context context) {
        return store(context).getLong(BORROWED_AT, 0);
    }

    static int debuggingBorrowedIn(Context context) {
        return store(context).getInt(BORROWED_IN, -1);
    }

    /** @return whether it is written down for certain */
    static boolean debuggingBorrowed(Context context, long at, int boot) {
        return store(context).edit().putLong(BORROWED_AT, at).putInt(BORROWED_IN, boot).commit();
    }

    /** The same for wireless debugging. */
    static boolean isWirelessBorrowed(Context context) {
        return store(context).getBoolean(WIRELESS_BORROWED, false);
    }

    static boolean wirelessBorrowed(Context context, boolean borrowed) {
        return store(context).edit().putBoolean(WIRELESS_BORROWED, borrowed).commit();
    }

    static void debuggingGivenBack(Context context) {
        store(context).edit().remove(BORROWED_AT).remove(BORROWED_IN).commit();
    }

    /** The id of the AI service that the user has chosen, see {@link AiService#chosen}. */
    static String service(Context context) {
        return store(context).getString(SERVICE, "");
    }

    static void service(Context context, AiService service) {
        store(context).edit().putString(SERVICE, service.id).apply();
    }

    /** Whether the phone is reachable for the personal assistants of the user. */
    static boolean assistants(Context context) {
        return store(context).getBoolean(ASSISTANTS, false);
    }

    static void assistants(Context context, boolean on) {
        store(context).edit().putBoolean(ASSISTANTS, on).apply();
    }

    /** Whether assistants may ask for calls. Off until the user decides otherwise: the first ones were connected for a test only. */
    static boolean mayAskForCalls(Context context) {
        return store(context).getBoolean(ASSISTANTS_ASK, false);
    }

    static void mayAskForCalls(Context context, boolean may) {
        store(context).edit().putBoolean(ASSISTANTS_ASK, may).apply();
    }

    /** Whether assistants may read calls that begin from now on. Callers are told so in the opening then. */
    static boolean mayReadCalls(Context context) {
        return store(context).getBoolean(ASSISTANTS_READ, false);
    }

    static void mayReadCalls(Context context, boolean may) {
        store(context).edit().putBoolean(ASSISTANTS_READ, may).apply();
    }

    /** Whether assistants may step into a call that they are allowed to read. */
    static boolean mayGuideCalls(Context context) {
        return mayReadCalls(context) && store(context).getBoolean(ASSISTANTS_GUIDE, false);
    }

    static void mayGuideCalls(Context context, boolean may) {
        store(context).edit().putBoolean(ASSISTANTS_GUIDE, may).apply();
    }

    /** Whether calls that the AI has placed are kept for 30 days, with the words of both sides. The user has decided for it. */
    static boolean keepCalls(Context context) {
        return store(context).getBoolean(KEEP_CALLS, true);
    }

    static void keepCalls(Context context, boolean keep) {
        store(context).edit().putBoolean(KEEP_CALLS, keep).apply();
    }

    private static SharedPreferences store(Context context) {
        return context.getSharedPreferences("preferences", Context.MODE_PRIVATE);
    }
}
