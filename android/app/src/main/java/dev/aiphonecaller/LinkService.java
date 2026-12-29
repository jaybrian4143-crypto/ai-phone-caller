package dev.aiphonecaller;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the phone reachable for the assistants, in a process of its own. It carries requests to {@link AssistantGate} in the
 * main process and the answers back, and understands neither.
 */
public final class LinkService extends Service {
    private static final String TAG = "AiCallLink";
    private static final String CHANNEL = "link";
    /** Part of the public address, so it stays the same and says nothing about the user. */
    private static final String HOSTNAME = "handset";
    /** The numbers of the other services are 1 to 3. */
    private static final int NOTIFICATION = 20;
    /** More than can wait for news of a call at the same time, see Assistants. */
    private static final int CARRIERS = 6;
    /** How long to leave a tunnel alone that has ended by itself, before it is opened again. */
    private static final int REST = 30;
    private static final long LOOK_EVERY_MS = 1000;
    /** Seconds without the app until it is looked for from here. Android is faster, when it does it. Doubles each time, for an app that crashes again and again. */
    private static final int PATIENCE = 10;
    private static final int MOST_PATIENCE = 640;
    /** Seconds that the app has to be there before a crash counts as the first one again. */
    private static final int STEADY = 60;
    /** Starting and stopping, strictly one after the other, also from one service to the next. */
    private static final ExecutorService ORDER = Executors.newSingleThreadExecutor();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile IAssistantGate gate;
    private volatile boolean isRunning;
    private String told;
    private String logged;
    private int resting;
    private int missing;
    private int present;
    private int patience = PATIENCE;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            gate = IAssistantGate.Stub.asInterface(binder);
            told = null; // a main process that has just started knows nothing yet
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            gate = null; // Android starts it again and connects, but not always, see lookForApp
        }
    };

    private final ConnectivityManager.NetworkCallback network = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            Tunnel.networkChanged();
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            Tunnel.networkChanged();
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        if (isRunning) return START_STICKY;
        isRunning = true;
        bind();
        open();
        for (int i = 0; i < CARRIERS; ++i) new Thread(this::carry, "carrier " + i).start();
        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(network);
        handler.post(this::look);
        return START_STICKY;
    }

    private void bind() {
        bindService(new Intent(this, AssistantGate.class), connection, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
    }

    /**
     * After a crash of the app, Android can give up on the binding (seen when the app was in front, and when it crashes twice within two minutes).
     * It then stays dead even when the app runs again, and every assistant gets an error.
     */
    private void lookForApp() {
        if (gate != null) {
            missing = 0;
            if (++present == STEADY) patience = PATIENCE;
            return;
        }
        present = 0;
        if (++missing < patience) return;
        missing = 0;
        patience = Math.min(2 * patience, MOST_PATIENCE);
        Log.i(TAG, "the app is missing, connecting anew");
        unbindService(connection);
        bind();
    }

    private void open() {
        String dir = new File(getNoBackupFilesDir(), "tailscale").getPath();
        ORDER.execute(() -> {
            if (isRunning && !Tunnel.start(dir, HOSTNAME)) Log.w(TAG, "the one before has not ended");
        });
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, getString(R.string.link_channel), NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.link_title))
                .setContentText(getString(R.string.link_text))
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, AssistantsActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    private void carry() {
        while (isRunning) {
            byte[] request = Tunnel.next();
            if (request == null) continue;
            long ticket = 0;
            byte[] answer = {};
            try {
                ticket = new JSONObject(new String(request, StandardCharsets.UTF_8)).getLong("ticket");
                IAssistantGate gate = this.gate;
                if (gate != null) answer = gate.handle(request);
            } catch (JSONException | RemoteException | RuntimeException error) {
                Log.w(TAG, "no answer: " + error.getClass().getSimpleName()); // the text could hold parts of the request
            }
            Tunnel.reply(ticket, answer == null ? new byte[0] : answer);
        }
    }

    /** Tells the main process about every change. The log gets the step only: no address, no login, no error text. */
    private void look() {
        if (!isRunning) return;
        lookForApp();
        String state = Tunnel.status();
        IAssistantGate gate = this.gate;
        if (gate != null && !state.equals(told)) {
            try {
                gate.onState(state);
                told = state;
            } catch (RemoteException gone) {
                // It is told again when it is back.
            }
        }
        try {
            JSONObject now = new JSONObject(state);
            String step = now.getString("step");
            resting = step.equals("stopped") ? resting + 1 : 0;
            if (resting > REST) {
                resting = 0;
                open();
            }
            String line = step + (now.has("error") ? ", error" : "") + (now.has("seen") ? ", reached from outside" : "");
            if (!line.equals(logged)) Log.i(TAG, line);
            logged = line;
        } catch (JSONException impossible) {
            Log.w(TAG, "state is unreadable");
        }
        handler.postDelayed(this::look, LOOK_EVERY_MS);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (!isRunning) return;
        isRunning = false;
        getSystemService(ConnectivityManager.class).unregisterNetworkCallback(network);
        unbindService(connection);
        ORDER.execute(() -> Log.i(TAG, Tunnel.stop() ? "stopped" : "still closing"));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
