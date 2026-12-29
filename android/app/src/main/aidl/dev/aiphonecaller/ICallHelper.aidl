package dev.aiphonecaller;

/**
 * What the app may ask of the helper process, which runs with the adb shell identity. Every call or
 * dry run is a request with a number of its own, larger than all before it.
 */
interface ICallHelper {
    // How a request turned out.
    const int PENDING = 0;
    const int REFUSED = 1;
    const int BUSY = 2;
    const int UNREADABLE = 3;
    const int NOT_PLACED = 4;
    const int NOT_ANSWERED = 5;
    /** They have talked, and then the call was ended by the other party or in the phone's own call screen. */
    const int ANSWERED = 6;
    /** The call was left to the user, because they have taken it over or are in another one. */
    const int HANDED_OVER = 7;
    /** Something was dialed, but the call could not be told apart. The user has to look. */
    const int UNTRACEABLE = 8;
    const int TIME_LIMIT = 9;
    /** The sound of the call could not be opened or stopped working. */
    const int SOUND_FAILED = 10;
    /** During the call it was no longer certain that it was the one of the app. */
    const int LOST_SIGHT = 11;

    /** Called by Shizuku to end the process. */
    void destroy() = 16777114;

    /** Must be called first: when this binder dies, the helper hangs up its call and exits.
     *  @param endsDebugging whether debugging is only on for the helper, so that it is switched off when the helper ends */
    void attach(IBinder client, boolean endsDebugging) = 20;

    /** Ends the helper as soon as it has nothing to do any more. It takes on nothing new. */
    void finish() = 21;

    /** Lets the app switch debugging on and off. Says whether that has worked. */
    boolean allowDebuggingSwitch() = 22;

    /**
     * Calls a full phone number. After the answer, the other party's voice is written to toApp and
     * what arrives from fromApp is played to them. Both pipes are closed when the conversation is
     * over. Returns at once. Refuses short numbers, and refuses to start while there is any call.
     */
    void startCall(long request, String number, in ParcelFileDescriptor toApp, in ParcelFileDescriptor fromApp, int longestSeconds) = 9;

    /**
     * Stands in for a call, without the phone: writes ten seconds of silence to toApp at the pace of
     * a call and measures what arrives from fromApp. The last line of getLog holds the result.
     */
    void startDryRun(long request, in ParcelFileDescriptor toApp, in ParcelFileDescriptor fromApp) = 10;

    /**
     * Cancels the request, and ends its call if it was already dialed. True when nothing is left to
     * do, false when the end could not be confirmed; the helper goes on trying by itself.
     */
    boolean hangUp(long request) = 11;

    /**
     * Gets ready for a ringing call with this id of Telecom: makes sure that it is the only call, and turns the
     * microphone off. The app answers it right after that. False, with nothing changed, when that must not happen.
     * As long as joinCall has not followed, the call is none of the helper's business and is never ended; after a
     * few seconds without it the microphone is on again.
     */
    boolean claimRinging(long request, String call) = 14;

    /**
     * The same for a call of another app, one of those that the helper knows. From here on the app plays to the helper
     * instead of the phone, and records what the helper gives it instead of the microphone.
     */
    boolean claimAppCall(long request, String call, String app) = 18;

    /**
     * The app itself has answered the claimed call. From here on everything is as after startCall: the pipes carry
     * the sound, and the helper sees to it that the call ends.
     */
    void joinCall(long request, in ParcelFileDescriptor toApp, in ParcelFileDescriptor fromApp, int longestSeconds) = 15;

    /**
     * Takes over a call that the user is placing in another app, one of those that the helper knows, and that nobody has answered
     * yet. It has to be the only call. True: from here on everything is as after startCall, only that nothing is dialed, and
     * the app plays to the helper and records what the helper gives it. False: the call was not touched and goes on
     * with the user, and both pipes are closed.
     */
    boolean takeAppCall(long request, String call, String app, in ParcelFileDescriptor toApp, in ParcelFileDescriptor fromApp, int longestSeconds) = 19;

    /** Leaves the call of the request to the user, with the microphone on. It is not ended any more. */
    void release(long request) = 16;

    /** The id that Telecom has given to the call of the request, or null as long as it is not known. */
    String getCall(long request) = 17;

    /** One of the constants above. */
    int getOutcome(long request) = 12;

    /**
     * Lets this app, and no other, see the calls of the phone and answer or end a single one of them, or takes
     * that away again. False when the phone refuses.
     */
    boolean allowCallControl(boolean allow) = 13;

    /** Everything reported since the last start. */
    String getLog() = 6;
}
