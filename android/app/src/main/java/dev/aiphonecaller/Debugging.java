package dev.aiphonecaller;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Switches debugging on only for as long as the AI needs its helper, because some apps, banks above all, do not open while it is on.
 * {@link HelperLink} decides when. Whatever happens, it has to be off again afterwards: the app does that, the helper does it when the
 * app is gone, and the alarm here when both are.
 *
 * Without a Wi-Fi the debugging service can only be reached over the port that `adb tcpip` opens. That port comes back whenever
 * debugging is switched on, until the phone restarts. Then it has to be opened again over wireless debugging.
 */
final class Debugging {
    static final String TAG = "AiCallDebugging";
    private static final String USB = Settings.Global.ADB_ENABLED;
    private static final String WIRELESS = "adb_wifi_enabled";
    private static final String SHIZUKU = "moe.shizuku.privileged.api";
    /** The certificate of the Shizuku that the user has installed (CN=Rikka), read on 2026-12-28. Its program runs with the rights of the shell. */
    private static final String SHIZUKU_MAKER = "268b5590e868fb08bae7e0ac413564cd1ff88f5ccff74af9dbd0dc918e30db30";
    private static final int PORT = 5555;
    /** adbd answers about 30 ms after it was switched on. */
    private static final long THERE_WITHIN_MS = 4_000;
    private static final long FOUND_WITHIN_MS = 20_000;
    /** What announces the port in the network is started together with wireless debugging the first time after a restart of the phone, and is too late
     *  for that time: adbd does not try again (seen on 2026-12-29). Otherwise it takes a second or two. */
    private static final long ANNOUNCED_WITHIN_MS = 5_000;
    private static final long REMEMBERED_WITHIN_MS = 2_000;
    /** Longer than any call of the AI. After that nobody is using it any more, whatever has become of them. */
    private static final long FORGOTTEN_AFTER_MS = 15 * 60_000;

    /** Android has switched wireless debugging off again, as it does in a Wi-Fi that the user has not allowed for it. Each try there may ask them. */
    static final class NotInThisWifi extends IOException {
        NotInThisWifi(String message) {
            super(message);
        }
    }

    private Debugging() {}

    /** Whether the app may switch it. The helper has to allow that once. */
    static boolean isAllowed(Context context) {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Whether the port has been opened since the phone was started, as far as is known. */
    static boolean hasPort(Context context) {
        return Preferences.portOpenedIn(context) == boot(context);
    }

    /** Switches it on, unless the user has done so. Then it is theirs and stays on.
     *  @return whether it has to be switched off afterwards */
    static synchronized boolean on(Context context) throws IOException {
        if (isOn(context, USB)) return Preferences.isDebuggingBorrowed(context);
        // Before anything else, so that it cannot be forgotten.
        if (!Preferences.debuggingBorrowed(context, SystemClock.elapsedRealtime(), boot(context))) throw new IOException(context.getString(R.string.not_stored));
        watch(context);
        if (set(context, USB, true)) return true;
        off(context);
        throw new IOException(context.getString(R.string.debugging_not_allowed));
    }

    /** Only when nobody uses it any more. Leaves it alone if the user has switched it on. */
    static synchronized void off(Context context) {
        if (!Preferences.isDebuggingBorrowed(context)) return;
        if (!set(context, USB, false)) {
            Log.w(TAG, "could not be switched off");
            watch(context); // which tries again
            return;
        }
        Preferences.debuggingGivenBack(context);
        if (!Preferences.isWirelessBorrowed(context)) context.getSystemService(AlarmManager.class).cancel(alarm(context));
        Log.i(TAG, "off");
    }

    /** The same for wireless debugging, which is only borrowed to open the port. */
    static synchronized void wirelessOff(Context context) {
        if (!Preferences.isWirelessBorrowed(context)) return;
        if (set(context, WIRELESS, false)) Preferences.wirelessBorrowed(context, false);
        else watch(context);
    }

    /** Whether the user has left it on, and other apps may mind. */
    static boolean isLeftOn(Context context) {
        return isOn(context, USB) && !Preferences.isDebuggingBorrowed(context) || isOn(context, WIRELESS) && !Preferences.isWirelessBorrowed(context);
    }

    /** The helper has done it, or the user. */
    static synchronized boolean isOffAlready(Context context) {
        if (isOn(context, USB)) return false;
        Preferences.debuggingGivenBack(context);
        return true;
    }

    /** Both kinds, also when the user has switched them on. */
    static synchronized boolean allOff(Context context) {
        boolean isOff = set(context, WIRELESS, false);
        isOff &= set(context, USB, false);
        if (!isOff) return false;
        Preferences.debuggingGivenBack(context);
        Preferences.wirelessBorrowed(context, false);
        return true;
    }

    /** Whether it was switched on so long ago that whoever did it must be gone. In the meantime the helper may still be ending a call. */
    static boolean isForgotten(Context context) {
        return Preferences.isDebuggingBorrowed(context) && (Preferences.debuggingBorrowedIn(context) != boot(context)
                || SystemClock.elapsedRealtime() - Preferences.debuggingBorrowedAt(context) >= FORGOTTEN_AFTER_MS);
    }

    static void watch(Context context) {
        context.getSystemService(AlarmManager.class).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + FORGOTTEN_AFTER_MS, alarm(context));
    }

    private static PendingIntent alarm(Context context) {
        return PendingIntent.getBroadcast(context, 0, new Intent(context, Watch.class), PendingIntent.FLAG_IMMUTABLE);
    }

    /** Looks from time to time whether debugging was left on. */
    public static final class Watch extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            PendingResult result = goAsync();
            new Thread(() -> {
                try {
                    HelperLink.tidyUp(context.getApplicationContext());
                    if (Preferences.isDebuggingBorrowed(context) || Preferences.isWirelessBorrowed(context)) watch(context);
                } finally {
                    result.finish();
                }
            }, "debugging-watch").start();
        }
    }

    /** Whether a start can be tried and found out about until then. With less time adbd would seem to be gone although it is only slow. */
    static boolean canStartBefore(long end) {
        return SystemClock.elapsedRealtime() + THERE_WITHIN_MS <= end;
    }

    /** Debugging has to be on. Starts Shizuku with its own program, as it would do itself. Never asks the user for anything.
     *  @param end when nobody waits for it any more, so nothing is started after that
     *  @return whether the starter has done its part. Otherwise nothing is certain: the connection has broken off, or it was too late.
     *  Throws when it cannot work. */
    static boolean startShizuku(Context context, long end) throws IOException, InterruptedException {
        ApplicationInfo shizuku;
        try {
            shizuku = context.getPackageManager().getApplicationInfo(SHIZUKU, 0);
        } catch (PackageManager.NameNotFoundException none) {
            throw new IOException(context.getString(R.string.shizuku_missing));
        }
        if (!context.getPackageManager().hasSigningCertificate(SHIZUKU, HexFormat.of().parseHex(SHIZUKU_MAKER), PackageManager.CERT_INPUT_SHA256)) {
            throw new IOException(context.getString(R.string.shizuku_other));
        }
        // The starter is over before what it has started has a session of its own, and adbd gives every command a terminal. Its end would
        // hang up on the new Shizuku, about one time in eight.
        String start = "shell:trap '' HUP; " + shizuku.nativeLibraryDir + "/libshizuku.so --apk=" + shizuku.sourceDir;
        try (AdbConnection adbd = connect(0)) {
            return SystemClock.elapsedRealtime() < end && adbd.run(start).contains("shizuku_starter exit with 0");
        } catch (ConnectException closed) {
            Preferences.portOpenedIn(context, -1);
            PortJob.seeToIt(context);
            throw new IOException(context.getString(R.string.port_closed_text));
        } catch (AdbConnection.NotAllowed unknown) { // adbd has turned down a good signature, so the user has taken the key back
            Preferences.knowsDebuggingKey(context, false); // so that they can connect again
            PortJob.seeToIt(context);
            throw new IOException(context.getString(R.string.debugging_key_unknown));
        } catch (IOException cutOff) { // adbd may start anew right after it was switched on
            return false;
        }
    }

    /** Signs in over the port that is open already, which somebody has done from a computer the first time. The user is asked to allow the key.
     *  @return false when the port is closed */
    static boolean meet(Context context, int askUserMs) throws IOException, InterruptedException {
        boolean isOurs = on(context);
        try {
            try (AdbConnection adbd = connect(askUserMs)) {
                adbd.run("shell:true");
            }
            Preferences.portOpenedIn(context, boot(context));
            seeThatItIsRemembered();
            Preferences.knowsDebuggingKey(context, true);
            return true;
        } catch (ConnectException closed) {
            return false;
        } finally {
            if (isOurs) off(context);
        }
    }

    /** A key that was allowed only this once is of no use: the next call would be turned down. The user has done that on 2026-12-28. */
    private static void seeThatItIsRemembered() throws IOException, InterruptedException {
        for (long end = SystemClock.elapsedRealtime() + REMEMBERED_WITHIN_MS; ; Thread.sleep(100)) {
            try {
                connect(0).close();
                return;
            } catch (AdbConnection.NotAllowed notYet) { // Android writes the key down only after it has let it in
                if (SystemClock.elapsedRealtime() >= end) throw notYet;
            }
        }
    }

    /**
     * Opens the port over wireless debugging, which needs a Wi-Fi that the user has allowed for that. Leaves everything as it was, but
     * ends Shizuku and everything that was started with it, so nobody must be using it.
     */
    static void openPort(Context context) throws IOException, InterruptedException {
        boolean wasOn = isOn(context, WIRELESS);
        if (!wasOn) {
            if (!Preferences.wirelessBorrowed(context, true)) throw new IOException(context.getString(R.string.not_stored));
            watch(context);
        }
        try {
            wirelessAnew(context); // switching USB debugging off ends adbd on this phone although wireless debugging is on, and only this brings it back
            AdbKey key = key();
            if (!askForPort(context, key, ANNOUNCED_WITHIN_MS)) {
                if (!isOn(context, WIRELESS)) throw new NotInThisWifi(context.getString(R.string.wireless_not_found));
                Log.i(TAG, "not announced, so once more");
                wirelessAnew(context);
                if (!askForPort(context, key, FOUND_WITHIN_MS)) throw new IOException(context.getString(R.string.wireless_not_found));
            }
            SystemClock.sleep(500); // adbd ends and comes back with the port
            connect(0).close();
            Preferences.portOpenedIn(context, boot(context));
            Log.i(TAG, "the port is open");
        } finally {
            wirelessOff(context); // unless the user has switched it on
        }
    }

    private static void wirelessAnew(Context context) throws IOException {
        if (isOn(context, WIRELESS)) {
            set(context, WIRELESS, false);
            SystemClock.sleep(500);
        }
        if (!set(context, WIRELESS, true)) throw new IOException(context.getString(R.string.debugging_not_allowed));
    }

    /** @return false when wireless debugging was not found in the network. Otherwise adbd was asked; whether that has worked shows on the port. */
    private static boolean askForPort(Context context, AdbKey key, long withinMs) throws IOException, InterruptedException {
        long end = SystemClock.elapsedRealtime() + withinMs;
        try (Search search = new Search(context)) {
            while (true) {
                Integer port = search.ports.poll(Math.max(0, end - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
                if (port == null) return false;
                try (AdbConnection adbd = AdbConnection.openSecured(port, key)) {
                    Preferences.portOpenedIn(context, -1); // until it is certain that adbd has come back with it
                    try {
                        adbd.run("tcpip:" + PORT);
                    } catch (IOException cutOff) {
                        // adbd starts anew and may not get round to saying goodbye.
                    }
                    return true;
                } catch (ConnectException old) {
                    // The network still remembers the port of before.
                }
            }
        } catch (AdbConnection.NotAllowed perhaps) { // with TLS a connection that has just broken off looks the same, so the key still counts
            throw new IOException(context.getString(R.string.wireless_refused));
        } catch (GeneralSecurityException error) {
            throw new IOException(error);
        }
    }

    private static AdbKey key() throws IOException {
        try {
            return AdbKey.load();
        } catch (GeneralSecurityException error) {
            throw new IOException(error);
        }
    }

    /** Waits a moment for adbd to come up. */
    private static AdbConnection connect(int askUserMs) throws IOException, InterruptedException {
        AdbKey key = key();
        for (long end = SystemClock.elapsedRealtime() + THERE_WITHIN_MS; ; Thread.sleep(30)) {
            try {
                return AdbConnection.open(PORT, key, askUserMs);
            } catch (AdbConnection.NotAllowed unknown) {
                throw unknown;
            } catch (IOException notYet) {
                if (SystemClock.elapsedRealtime() >= end) throw notYet;
            } catch (GeneralSecurityException error) {
                throw new IOException(error);
            }
        }
    }

    /** Finds the ports on which wireless debugging of this very phone listens. They change every time. */
    private static final class Search implements NsdManager.DiscoveryListener, AutoCloseable {
        private static final String TYPE = "_adb-tls-connect._tcp";
        final BlockingQueue<Integer> ports = new LinkedBlockingQueue<>();
        private final NsdManager manager;

        Search(Context context) {
            manager = context.getSystemService(NsdManager.class);
            manager.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, this);
        }

        @Override
        @SuppressWarnings("deprecation") // what has replaced it goes on telling about changes, which nobody needs here
        public void onServiceFound(NsdServiceInfo found) {
            manager.resolveService(found, Runnable::run, new NsdManager.ResolveListener() {
                @Override
                public void onServiceResolved(NsdServiceInfo service) {
                    if (service.getHostAddresses().stream().anyMatch(Search::isOwn)) ports.add(service.getPort());
                }

                @Override
                public void onResolveFailed(NsdServiceInfo service, int error) {
                    Log.w(TAG, "a service was not resolved: " + error);
                }
            });
        }

        private static boolean isOwn(InetAddress address) {
            try {
                return NetworkInterface.getByInetAddress(address) != null;
            } catch (SocketException unknown) {
                return false;
            }
        }

        @Override
        public void close() {
            try {
                manager.stopServiceDiscovery(this);
            } catch (IllegalArgumentException neverBegun) {
                // Then there is nothing to stop.
            }
        }

        @Override
        public void onStartDiscoveryFailed(String type, int error) {
            Log.w(TAG, "no search: " + error);
        }

        @Override
        public void onStopDiscoveryFailed(String type, int error) {}

        @Override
        public void onDiscoveryStarted(String type) {}

        @Override
        public void onDiscoveryStopped(String type) {}

        @Override
        public void onServiceLost(NsdServiceInfo lost) {}
    }

    private static boolean isOn(Context context, String what) {
        return Settings.Global.getInt(context.getContentResolver(), what, 0) != 0;
    }

    /** @return whether it is so now */
    private static boolean set(Context context, String what, boolean on) {
        try {
            Settings.Global.putInt(context.getContentResolver(), what, on ? 1 : 0);
        } catch (SecurityException notAllowed) {
            Log.w(TAG, "the app may not switch it any more");
        }
        return isOn(context, what) == on;
    }

    /** Grows with every start of the phone. */
    private static int boot(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, 0);
    }
}
