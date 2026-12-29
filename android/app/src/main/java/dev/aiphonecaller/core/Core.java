package dev.aiphonecaller.core;

/** The native methods of the Rust core, implemented in core/src/android.rs. */
public final class Core {
    static {
        System.loadLibrary("ai_call_core");
    }

    private Core() {}

    /** Samples that {@link #toCallFormat} makes out of one frame. */
    public static final int CALL_FRAME_SAMPLES = AiConversation.FRAME_BYTES / 2 * 4;

    /** Converts one frame of AI speech for the call. Takes and returns the last sample, to join the frames. */
    public static native short toCallFormat(byte[] frame, short[] output, short previous);

    /** How loud a frame is, in percent. */
    public static native int level(byte[] frame);

    // Which call is which. All of these take the text that Android's Telecom service dumps.

    /** What has become of the call with this id: one of the numbers of Standing in calls.rs. */
    public static native int callStanding(byte[] list, String id);

    /** The id of the call that is being placed, or null unless there is exactly one. */
    public static native String placedCall(byte[] list);

    /** 1 when there is no other call than this one, not even one that rings. */
    public static native int isOnlyCall(byte[] list, String id);

    /** 1 when the call with this id rings and there is no other call, not even one of an app.
     *  @param app the package whose call it has to be, or null for a call of the mobile network */
    public static native int ringsAlone(byte[] list, String id, String app);

    /** 1 when the call with this id is being placed on this phone, in the app with this package, and there is no other call. */
    public static native int placedAlone(byte[] list, String id, String app);

    /** 1 when there is any call, 0 when there is none, -1 when that cannot be told. */
    public static native int phoneOccupied(byte[] list);

    /** What to do next in order to end a call: one of the numbers of EndStep in calls.rs. */
    public static native int endStep(int standing, int sent, long sinceSentMs, long elapsedMs);

    /** Whether the AI may answer a ringing call: one of the numbers of RingStep in ringing.rs, from the bits of its facts. */
    public static native int ringStep(int facts, long ringingMs, long waitMs);

    /**
     * Lets the AI speak a text in advance and waits for it, which takes some seconds. Returns the sound only if it is that
     * text word for word. Otherwise returns null, with the reason in the first place of problem.
     * @param service one of the names in service.rs, here and in everything below
     */
    public static native byte[] recite(String service, String apiKey, String text, String[] problem);

    // The result of a call, see summary.rs.

    /** The question to the language model about a finished call. */
    public static native String summaryRequest(String service, String task, String transcript);

    /** The checked result as JSON, or null when the response holds none. */
    public static native String checkSummary(String service, String response, String transcript);

    // For AiConversation, which makes sure that a session is not used after it was closed.

    /** The last four are null when the AI calls somebody. The sounds come from {@link #recite}. */
    static native long open(String service, String apiKey, String instructions, String topic, String opening, byte[] openingSound,
                            String notAvailable, byte[] notAvailableSound);

    static native void refuseConnection(long session);

    static native void guide(long session, String note, boolean atOnce);

    static native void wrapUp(long session);

    static native String awaitReady(long session, int seconds);

    static native int step(long session, byte[] heard, byte[] spoken);

    static native int check(long session);

    static native void finish(long session);

    static native int isComplete(long session);

    static native void conclude(long session);

    static native String[] takeLog(long session);

    static native void close(long session);

    /** Sends a letter of {@link AssistantDesk} to the address on the internet that is in it. Takes up to ten seconds.
     *  @param answer gets the body in base64, or the reason when the status is 0
     *  @return the status, or 0 when there was no answer */
    public static native int post(String letter, String[] answer);

    // For AssistantDesk. A desk is never closed: there is one as long as the app runs.

    static native long openDesk(String origin, String stored, String tools);

    static native String deskCommand(long desk, byte[] command);
}
