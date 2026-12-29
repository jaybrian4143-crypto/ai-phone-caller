package dev.aiphonecaller;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.util.Log;

import java.io.IOException;

/**
 * After a restart of the phone: opens the port of the debugging service as soon as there is a Wi-Fi, see {@link Debugging}. This happens in
 * the running app, because Android holds every job back while the phone is hot, which it is for minutes after a restart (seen on
 * 2026-12-29). {@link PortJob} is there for when the app does not go on running.
 */
final class PortOpener extends ConnectivityManager.NetworkCallback {
    /** Before each try. After the last one the user is told, and it begins anew with the next Wi-Fi or when they open the app. */
    private static final long[] PAUSES_MS = {0, 20_000, 60_000, 5 * 60_000};
    private static PortOpener known;

    private final Context context;
    private Network wifi;
    /** Where the user has not allowed it. Left to {@link PortJob}, which seldom tries. */
    private Network refusing;
    private boolean isWorking;

    private PortOpener(Context context) {
        this.context = context;
    }

    /** Returns at once. Does nothing when it is at it already. */
    static synchronized void start(Context context) {
        if (!PortJob.isNeeded(context)) return;
        if (known != null) {
            known.work();
            return;
        }
        known = new PortOpener(context.getApplicationContext());
        context.getSystemService(ConnectivityManager.class).registerNetworkCallback( // tells about a Wi-Fi that is there already as well
                new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), known);
    }

    @Override
    public synchronized void onAvailable(Network network) {
        wifi = network;
        Log.i(Debugging.TAG, "a Wi-Fi is there");
        work();
    }

    @Override
    public synchronized void onLost(Network network) {
        if (network.equals(wifi)) wifi = null;
    }

    private synchronized void work() {
        if (isWorking || next() == null) return;
        new Thread(this::tryUntilOpen, "open-port").start();
    }

    /** The Wi-Fi to try it in, or null when there is nothing to do. Then whoever comes next begins anew. */
    private synchronized Network next() {
        isWorking = wifi != null && !wifi.equals(refusing) && PortJob.isNeeded(context);
        return isWorking ? wifi : null;
    }

    private synchronized void rest() {
        isWorking = false;
    }

    /** Goes on at once if the phone is in another Wi-Fi by now. */
    private synchronized void giveUpIn(Network refused) {
        refusing = refused;
        isWorking = false;
        work();
    }

    private void tryUntilOpen() {
        try {
            for (long pause : PAUSES_MS) {
                Thread.sleep(pause);
                Network here = next();
                if (here == null) return;
                Log.i(Debugging.TAG, "opening the port from the app, after a pause of " + pause + " ms");
                try {
                    HelperLink.openPort(context, () -> PortJob.isNeeded(context));
                } catch (Debugging.NotInThisWifi refused) {
                    Log.w(Debugging.TAG, "not in this Wi-Fi");
                    giveUpIn(here);
                    return;
                } catch (IOException problem) {
                    Log.w(Debugging.TAG, "the port was not opened: " + problem.getClass().getSimpleName()); // never the message, which can name addresses
                }
                if (!PortJob.isNeeded(context)) {
                    PortJob.settle(context);
                    break;
                }
            }
            if (PortJob.isNeeded(context)) ReadyJob.tell(context);
            rest();
        } catch (InterruptedException nobodyDoesThat) {
            rest();
        }
    }
}
