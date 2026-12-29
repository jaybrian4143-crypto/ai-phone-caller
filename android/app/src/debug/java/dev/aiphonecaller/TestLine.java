package dev.aiphonecaller;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.util.Log;

/**
 * A line that exists only inside this phone, without any network, sound or cost. Android treats its calls
 * like those of an app such as Messenger, so it can be tried out what the app does with a call that comes in.
 */
public final class TestLine extends ConnectionService {
    static final String NUMBER = "0212345678";
    private static final String RINGS_MS = "rings_ms";
    private static final String NUMBER_AFTER_MS = "number_after_ms";
    private static final String TAKEN_AFTER_MS = "taken_after_ms";
    private static final String LASTS_MS = "lasts_ms";
    private static final long NEVER_LONGER_THAN_MS = 20_000;
    static volatile boolean isVideo;
    private static volatile Connection current;

    /** The caller turns the camera on. Android tells the app some time later. */
    static void turnToVideo() {
        new Handler(Looper.getMainLooper()).post(() -> current.setVideoState(VideoProfile.STATE_BIDIRECTIONAL));
    }

    /** Lets the phone ring. The number shows up after the first time, the user answers after the second (0 for never), and
     *  the caller gives up after the third. */
    static void ring(Context context, long numberAfterMs, long takenAfterMs, long ms) {
        PhoneAccountHandle account = account(context);
        Bundle extras = new Bundle();
        extras.putLong(NUMBER_AFTER_MS, numberAfterMs);
        extras.putLong(TAKEN_AFTER_MS, takenAfterMs);
        extras.putLong(RINGS_MS, Math.min(ms, NEVER_LONGER_THAN_MS));
        Bundle call = new Bundle();
        call.putBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS, extras);
        context.getSystemService(TelecomManager.class).addNewIncomingCall(account, call);
    }

    /** The user calls somebody, who answers after the first time (0 for never) and hangs up after the second. The address is not a
     *  phone number, so that this can never become a call of the SIM card. */
    @SuppressLint("MissingPermission") // for calls of its own line it needs no other than MANAGE_OWN_CALLS
    static void place(Context context, boolean isVideo, long answeredAfterMs, long ms) {
        Bundle extras = new Bundle();
        extras.putLong(TAKEN_AFTER_MS, answeredAfterMs);
        extras.putLong(LASTS_MS, Math.min(ms, NEVER_LONGER_THAN_MS));
        Bundle call = new Bundle();
        call.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account(context));
        call.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, extras);
        if (isVideo) call.putInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE, VideoProfile.STATE_BIDIRECTIONAL);
        context.getSystemService(TelecomManager.class).placeCall(Uri.fromParts("test", "somebody", null), call);
    }

    private static PhoneAccountHandle account(Context context) {
        PhoneAccountHandle account = new PhoneAccountHandle(new ComponentName(context, TestLine.class), "test");
        context.getSystemService(TelecomManager.class).registerPhoneAccount(PhoneAccount.builder(account, "test")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED | PhoneAccount.CAPABILITY_VIDEO_CALLING | PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING).build());
        return account;
    }

    @Override
    public Connection onCreateOutgoingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        Connection line = line();
        line.setAddress(request.getAddress(), TelecomManager.PRESENTATION_ALLOWED);
        line.setVideoState(request.getVideoState());
        line.setDialing();
        Handler later = new Handler(Looper.getMainLooper());
        long answeredAfterMs = request.getExtras().getLong(TAKEN_AFTER_MS);
        if (answeredAfterMs != 0) later.postDelayed(line::setActive, answeredAfterMs);
        later.postDelayed(() -> end(line, DisconnectCause.REMOTE), request.getExtras().getLong(LASTS_MS, 1_000));
        return line;
    }

    @Override
    public void onCreateOutgoingConnectionFailed(PhoneAccountHandle account, ConnectionRequest request) {
        Log.w("AiRing", "the phone refused to place the test call");
    }

    private static Connection line() {
        Connection line = new Connection() {
            @Override
            public void onAnswer() {
                setActive();
            }

            @Override
            public void onDisconnect() {
                end(this, DisconnectCause.LOCAL);
            }

            @Override
            public void onReject() {
                end(this, DisconnectCause.REJECTED);
            }
        };
        line.setConnectionProperties(Connection.PROPERTY_SELF_MANAGED);
        line.setCallerDisplayName("小\u202E明" + "長".repeat(60), TelecomManager.PRESENTATION_ALLOWED); // as somebody could call themself
        return line;
    }

    @Override
    public Connection onCreateIncomingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        Connection line = line();
        current = line;
        if (isVideo) line.setVideoState(VideoProfile.STATE_BIDIRECTIONAL);
        line.setRinging();
        Bundle extras = request.getExtras().getBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS);
        if (extras == null) extras = request.getExtras();
        long ms = extras.getLong(RINGS_MS, 1_000);
        long numberAfterMs = extras.getLong(NUMBER_AFTER_MS);
        Handler later = new Handler(Looper.getMainLooper());
        Runnable showNumber = () -> line.setAddress(Uri.fromParts("tel", NUMBER, null), TelecomManager.PRESENTATION_ALLOWED);
        if (numberAfterMs == 0) showNumber.run();
        else later.postDelayed(showNumber, numberAfterMs);
        long takenAfterMs = extras.getLong(TAKEN_AFTER_MS);
        if (takenAfterMs != 0) later.postDelayed(line::setActive, takenAfterMs);
        later.postDelayed(() -> end(line, DisconnectCause.MISSED), ms); // never leaves a call behind
        return line;
    }

    @Override
    public void onCreateIncomingConnectionFailed(PhoneAccountHandle account, ConnectionRequest request) {
        Log.w("AiRing", "the phone refused the test call");
    }

    private static void end(Connection line, int cause) {
        if (line.getState() == Connection.STATE_DISCONNECTED) return;
        line.setDisconnected(new DisconnectCause(cause));
        line.destroy();
    }
}
