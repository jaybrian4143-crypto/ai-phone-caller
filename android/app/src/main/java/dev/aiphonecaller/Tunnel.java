package dev.aiphonecaller;

/**
 * The library in Go that makes the phone reachable, see tunnel/go/jni/main.go. Only {@link LinkService} may touch this
 * class: a defect in Go ends its whole process, and that must never be the one that holds a call.
 */
final class Tunnel {
    static {
        System.loadLibrary("tunnel");
    }

    private Tunnel() {}

    /** False while an earlier one has not ended yet. */
    static native boolean start(String dir, String hostname);

    /** Waits up to 15 seconds; false if something is still open then. */
    static native boolean stop();

    static native String status();

    static native void networkChanged();

    /** The next request, or null after a second. */
    static native byte[] next();

    static native void reply(long ticket, byte[] answer);
}
