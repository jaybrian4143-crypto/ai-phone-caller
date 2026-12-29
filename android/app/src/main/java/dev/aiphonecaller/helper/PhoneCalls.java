package dev.aiphonecaller.helper;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.ByteArrayOutputStream;

/** The list of all calls on this phone, as text from Android's Telecom service. The Rust core reads it. */
final class PhoneCalls {
    // What has become of one call. The core uses the same numbers.
    static final int UNKNOWN = -1;
    static final int GONE = 0;
    static final int CALLING = 1;
    static final int TALKING = 2;
    static final int AWAY = 3;

    /** A list that comes later than this is of no use: whoever waits for it may have to hang up. */
    private static final long READ_WITHIN_MS = 2_000;

    private PhoneCalls() {}

    /** Empty when the list cannot be had in time, which the core takes for unknown. */
    static byte[] list() {
        try {
            IBinder telecom = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "telecom");
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (ParcelFileDescriptor source = pipe[0]) {
                try (ParcelFileDescriptor target = pipe[1]) {
                    telecom.dumpAsync(target.getFileDescriptor(), new String[0]);
                }
                return readAll(source);
            }
        } catch (Exception error) {
            return new byte[0];
        }
    }

    private static byte[] readAll(ParcelFileDescriptor source) throws Exception {
        StructPollfd ready = new StructPollfd();
        ready.fd = source.getFileDescriptor();
        ready.events = (short) OsConstants.POLLIN;
        ByteArrayOutputStream result = new ByteArrayOutputStream(1 << 18);
        byte[] part = new byte[1 << 16];
        for (long end = SystemClock.elapsedRealtime() + READ_WITHIN_MS; ; ) {
            long left = end - SystemClock.elapsedRealtime();
            if (left <= 0 || Os.poll(new StructPollfd[] {ready}, (int) left) == 0) return new byte[0];
            int count = Os.read(ready.fd, part, 0, part.length);
            if (count <= 0) return result.toByteArray();
            result.write(part, 0, count);
        }
    }
}
