package dev.aiphonecaller;

import android.telecom.Call;
import android.telecom.InCallService;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Android binds this service as long as there is a call, starts the app for it if necessary, and tells
 * about every single call. It has no screen of its own; the phone's call screen stays as it is.
 */
public final class CallWatch extends InCallService {
    private static final Map<String, Call> CALLS = new ConcurrentHashMap<>();

    @Override
    public void onCallAdded(Call call) {
        Call.Details about = call.getDetails();
        CALLS.put(about.getId(), call);
        if (about.getState() == Call.STATE_RINGING && about.getCallDirection() == Call.Details.DIRECTION_INCOMING) Ring.watch(this, call);
        else Handover.offer(this, call);
    }

    @Override
    public void onCallRemoved(Call call) {
        CALLS.values().remove(call);
    }

    @Override
    public void onDestroy() {
        CALLS.clear(); // Android does not tell about calls any more
        super.onDestroy();
    }

    /** Whether this is the only call of the phone, including those of apps. */
    boolean isAlone(Call call) {
        return getCalls().size() == 1 && getCalls().get(0) == call;
    }

    /** Ends this one call and no other. False when it is not known here, for example because the user has not allowed it. */
    static boolean disconnect(String id) {
        Call call = id == null ? null : CALLS.get(id);
        if (call == null) return false;
        call.disconnect();
        return true;
    }
}
