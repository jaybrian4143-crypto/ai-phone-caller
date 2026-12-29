package dev.aiphonecaller;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** The door between the process that is reachable from outside and {@link Assistants}. Not exported. */
public final class AssistantGate extends Service {
    private final IAssistantGate.Stub gate = new IAssistantGate.Stub() {
        @Override
        public byte[] handle(byte[] request) {
            return Assistants.get(AssistantGate.this).handle(request);
        }

        @Override
        public void onState(String state) {
            Assistants.get(AssistantGate.this).onState(state);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        HelperLink.startUnseen(this); // an assistant may ask for a call without anybody opening the app before
        return gate;
    }
}
