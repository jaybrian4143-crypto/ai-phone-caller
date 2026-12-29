package dev.aiphonecaller;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.telecom.Call;
import android.telecom.TelecomManager;
import android.util.Log;

import dev.aiphonecaller.core.AiConversation;
import dev.aiphonecaller.core.AssistantDesk;

import java.io.IOException;
import java.io.OutputStream;
import java.security.GeneralSecurityException;

/** Runs one AI call: placed, answered, or taken over from the user, who has placed it in another app. A foreground service, because the phone's call screen covers this app. */
public final class CallService extends Service implements AiConversation.Listener {
    private static final String TAG = "AiCallService";
    private static final String CHANNEL = "call";
    private static final int NOTIFICATION = 1;
    private static final String ACTION_HANG_UP = "hang_up";
    private static final int LONGEST_TALK_SECONDS = 300;
    private static final int LONGEST_ANSWERED_SECONDS = 180;
    private static final String CHANNEL_ANSWERED = "answered";
    private static final String ACTION_TAKE_OVER = "take_over";
    private static final String ACTION_REFUSE = "refuse";
    private static final String CHANNEL_URGENT = "urgent";
    private static final int NOTIFICATION_URGENT = 2;
    private static final int NOTIFICATION_NOT_READY = 3;
    private static final int NOTIFICATION_NOT_TAKEN = 4;
    /** The phone is ready for the next call only after that. */
    private static final long TELL_WITHIN_MS = 10_000;
    private static final int READY_TIMEOUT_SECONDS = 20;
    /** Sound only comes in while the helper is certain of its call, so recent sound proves that it is still there. */
    private static final long PROOF_LASTS_MS = 3_000;
    private static final long PLACED_WITHIN_MS = 10_000;
    /** For the user to find somebody in the other app and to call them. The same as in the texts. */
    private static final long CHOSEN_WITHIN_MS = 3 * 60_000;
    /** For the assistant that has asked for the call. */
    private static final String NOT_PLACED = "The call could not be placed.";

    enum Line { CLEAR, HANDED_OVER, TAKEN_OVER, ENDED_WITHOUT_HELPER, NOT_CLEAR }

    static final Ring.Attendant ATTENDANT = new Ring.Attendant() {
        @Override
        public boolean prepare(Context context, Ring ring) {
            return begin(context, new Request(AiService.chosen(context), ring));
        }

        @Override
        public boolean isBusy(Ring ring) {
            Request request = current;
            return request != null && request.ring != ring;
        }

        @Override
        public boolean hasHelper(Context context) {
            return HelperLink.state(context).isReady();
        }
    };

    /**
     * One call or check. Handed over inside the process, so that the number and task never pass
     * through the system. The id grows with every request.
     */
    private static final class Request {
        final long id = SystemClock.elapsedRealtimeNanos();
        volatile String number; // null for a check without a call, empty when a caller does not show it
        final String task;
        final Ring ring; // null unless the call has come in
        /** Where the user is going to place the call that the AI takes over. Null for calls that have come in, and for those with a number. */
        final OtherApp placedIn;
        /** Whose entry the AI has got, or null. */
        volatile People.Person person;
        /** The call that the user has placed there. */
        volatile Call placed;
        volatile boolean stopped;
        /** The user goes on with the call themself, so it must not be ended any more. */
        volatile boolean takenOver;
        /** What Telecom calls the call, as soon as that is known. */
        volatile String call;
        /** The helper that takes on this call. A later one would know nothing about it. */
        volatile ICallHelper helper;
        /** Whether that helper has been told to dial. */
        volatile boolean toldToDial;
        volatile long lastSoundAt;
        volatile boolean mutedBefore;
        /** It is certain what has become of the call. From then on nothing may be ended for it: the helper may be gone, and another call in front. */
        volatile boolean settled;
        /** No other app has to be watched for it any more. */
        volatile boolean needsNoControl;
        /** How the only attempt without the helper went. */
        Line withoutHelper;
        /** The request of an assistant that the user has allowed; null for a call of the user's own. */
        final AssistantDesk.Errand errand;
        /** Settled when the call begins as well: its words go to one company only. */
        final AiService service;
        /** Whether assistants may read this call. Settled when it begins, because the other party is told so. */
        volatile boolean readable;
        /** The caller has heard the opening to its end, with everything it says about their words. */
        volatile boolean told;
        volatile boolean objected;
        volatile boolean urgent;
        /** For the assistant: how it went, and the time under which the call is kept. */
        volatile String ending;
        volatile long keptAs;
        volatile PastCalls.PastCall kept;
        /** See LiveCall.begin. */
        volatile String key = "";
        /** Only as long as they talk. Belongs to the request, so that nothing meant for one call gets into the next. */
        volatile AiConversation conversation;

        /**
         * Whether assistants may follow it now. A caller has to have heard the opening to its end: whoever does not agree
         * hangs up then. If they object later all the same, nothing more is given, but what an assistant has read cannot be
         * taken back.
         */
        boolean mayBeFollowed() {
            return number != null && readable && !objected && !takenOver && (ring == null || told);
        }

        /** Whether the call belongs to another app. The ways of Android to end "the call" do nothing to it, or end another one. */
        boolean isOfOtherApp() {
            return placedIn != null || ring != null && ring.app() != null;
        }

        Request(AiService service, String number, String task, AssistantDesk.Errand errand) {
            this.service = service;
            this.number = number;
            this.task = task;
            this.errand = errand;
            ring = null;
            placedIn = null;
        }

        Request(AiService service, OtherApp placedIn, String task) {
            this.service = service;
            number = "";
            this.task = task;
            this.placedIn = placedIn;
            errand = null;
            ring = null;
        }

        Request(AiService service, Ring ring) {
            this.service = service;
            number = ring.number();
            task = "";
            errand = null;
            this.ring = ring;
            placedIn = null;
        }
    }

    private static Request next;
    private static volatile Request current;
    private Request request;
    private HelperLink.Loan loan;
    private boolean isKnown;
    private Ringer ringer;
    /** Exists from the end of the opening on, if the user wants recordings. */
    private Recorder recorder;
    private boolean mayRecord;
    /** The caller does not agree to what happens to their words, so nothing of them is kept. */
    private boolean isObjected;

    /** False when there is a call already, or when Android does not let the app start one now. */
    static boolean start(Context context, String number, String task) {
        return start(context, number, new Request(AiService.chosen(context), number, task, null));
    }

    /** The same for a call that an assistant has asked for and the user has allowed just now. */
    static boolean start(Context context, AssistantDesk.Errand allowed) {
        return start(context, allowed.number(), new Request(AiService.chosen(context), allowed.number(), allowed.task(), allowed));
    }

    private static boolean start(Context context, String number, Request request) {
        if (!begin(context, request)) return false;
        request.key = LiveCall.begin(number == null ? context.getString(R.string.check_title) : Look.nameOf(context, number), false);
        return true;
    }

    /** The user is going to place a call in that app, and the AI takes it over. False as above.
     *  @param person whom they want to call, or null; the AI then knows nothing about them */
    static boolean startIn(Context context, OtherApp app, People.Person person, String task) {
        Request request = new Request(AiService.chosen(context), app, task);
        request.person = person;
        if (!begin(context, request)) return false;
        request.key = LiveCall.begin(app.title, true);
        return true;
    }

    /** Whether Android has to tell CallWatch about calls, although the user may not want any answered. */
    static boolean needsControl() {
        Request request = current;
        return request != null && request.placedIn != null && !request.needsNoControl;
    }

    /** The user has heard the ringing, but does not want to take the call. */
    static void refuse() {
        Request request = current;
        AiConversation talking = request == null ? null : request.conversation;
        if (talking != null) talking.refuse();
    }

    /** What assistants are told about the call that they follow.
     *  @param number empty when it is hidden, or when there is none because the call belongs to another app
     *  @param who as on the screen
     *  @param task what the AI has been told to do
     *  @param person whose entry the AI has got, or null */
    record Followed(String number, String who, String task, People.Person person) {}

    /** @param call from {@link LiveCall#begin}. Null when this one is over, or must not be followed any more. */
    static Followed followed(String call) {
        Request request = current;
        if (request == null || !request.key.equals(call) || !request.mayBeFollowed()) return null;
        return new Followed(request.number, LiveCall.snapshot().who(), request.ring == null ? request.task : "Take a message from the caller.", request.person);
    }

    /** Whether this is a call that can be followed as soon as the caller has heard the opening. */
    static boolean isOpening(String call) {
        Request request = current;
        return request != null && request.key.equals(call) && request.ring != null && !request.told && request.readable && !request.objected && !request.takenOver;
    }

    /** @param note without a text to end the call; before anybody has answered there is nobody to say goodbye to
     *  @return false when this call is over, or ending already */
    static boolean pass(Context context, String call, AiConversation.Note note) {
        Request request = current;
        if (request == null || !request.key.equals(call) || !request.mayBeFollowed() || request.stopped) return false;
        LiveCall.Stage stage = LiveCall.snapshot().stage();
        AiConversation talking = request.conversation;
        if (stage == LiveCall.Stage.TALKING && talking != null) {
            talking.pass(note);
            return true;
        }
        if (note.text() != null || stage != LiveCall.Stage.CONNECTING && stage != LiveCall.Stage.CALLING) return false;
        note(context.getString(R.string.wrapped_up, note.by()));
        hangUp(context, request);
        return true;
    }

    private static synchronized boolean begin(Context context, Request request) {
        if (current != null) return false;
        next = request;
        try {
            context.startForegroundService(new Intent(context, CallService.class));
        } catch (IllegalStateException | SecurityException refused) {
            next = null;
            return false;
        }
        current = request;
        return true;
    }

    /** The user wants to talk to the other party themself. The AI leaves, and the call goes on. */
    static void takeOver() {
        Request request = current;
        if (request == null || request.ring == null && request.placed == null) return;
        request.takenOver = true;
        request.stopped = true;
    }

    /** Works at any time during a call, also when Shizuku and the helper are gone. */
    static void hangUp(Context context) {
        Request request = current;
        if (request != null) hangUp(context, request);
    }

    private static void hangUp(Context context, Request request) {
        request.stopped = true;
        Context app = context.getApplicationContext();
        new Thread(() -> endCall(app, request), "hang-up").start();
    }

    /** Ends the call of this request, or prevents it if it has not been dialed yet. */
    private static Line endCall(Context context, Request request) {
        ICallHelper helper = request.helper;
        if (helper == null || request.settled) return Line.CLEAR;
        if (request.takenOver) return release(context, request);
        // Android ends exactly this call. The helper then sees to it that it is over, and has to try by itself otherwise.
        boolean isEnding = CallWatch.disconnect(request.call);
        try {
            if (!helper.hangUp(request.id)) return Line.NOT_CLEAR;
        } catch (RemoteException gone) {
            if (isEnding) {
                context.getSystemService(AudioManager.class).setMicrophoneMute(request.mutedBefore);
                return Line.ENDED_WITHOUT_HELPER;
            }
            return request.toldToDial ? endWithoutHelper(context, request) : Line.CLEAR;
        }
        return outcome(request) == ICallHelper.HANDED_OVER ? Line.HANDED_OVER : Line.CLEAR;
    }

    /** The microphone has to be on again for the user, whatever has become of the helper. */
    private static Line release(Context context, Request request) {
        try {
            request.helper.release(request.id);
        } catch (RemoteException gone) {
            context.getSystemService(AudioManager.class).setMicrophoneMute(request.mutedBefore);
        }
        return Line.TAKEN_OVER;
    }

    /**
     * The helper has died, for example together with Shizuku. The app can only end the call in front,
     * so it needs proof that this is still its own: sound that came in a moment ago. There is only one
     * attempt, because afterwards nothing is certain any more.
     */
    private static Line endWithoutHelper(Context context, Request request) {
        synchronized (request) {
            if (request.settled) return Line.CLEAR;
            if (request.withoutHelper != null) return request.withoutHelper;
            request.withoutHelper = Line.NOT_CLEAR;
            if (SystemClock.elapsedRealtime() - request.lastSoundAt > PROOF_LASTS_MS) return Line.NOT_CLEAR;
            if (request.isOfOtherApp()) return Line.NOT_CLEAR; // Android ends only calls of the SIM card like this
            if (context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
                    && context.getSystemService(TelecomManager.class).endCall()) {
                request.withoutHelper = Line.ENDED_WITHOUT_HELPER;
            }
            // The helper had muted it, and nobody else is left to undo that.
            context.getSystemService(AudioManager.class).setMicrophoneMute(request.mutedBefore);
            return request.withoutHelper;
        }
    }

    /** What the helper says about the request, or PENDING when it is gone. */
    private static int outcome(Request request) {
        try {
            return request.helper.getOutcome(request.id);
        } catch (RemoteException gone) {
            return ICallHelper.PENDING;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_HANG_UP.equals(intent.getAction())) {
            hangUp(this);
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_TAKE_OVER.equals(intent.getAction())) {
            takeOver();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_REFUSE.equals(intent.getAction())) {
            refuse();
            return START_NOT_STICKY;
        }
        synchronized (CallService.class) {
            request = next;
            next = null;
        }
        showNotification(request != null && request.ring != null ? R.string.call_getting_ready : R.string.call_running, request == null || request.ring == null);
        if (request == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        new Thread(() -> {
            try {
                if (request.ring != null) attend();
                else call();
            } catch (IOException problem) {
                failed(problem.getMessage(), problem);
            } catch (RemoteException gone) {
                failed(getString(R.string.helper_lost), gone);
            } catch (GeneralSecurityException | RuntimeException error) {
                failed(getString(R.string.problem, error.getClass().getSimpleName()), error);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                if (recorder != null) recorder.discard(); // does nothing once it is finished
                if (request.errand != null) {
                    Assistants.get(this).settle(request.errand.id(), request.ending != null ? request.ending : NOT_PLACED, request.keptAs);
                }
                request.needsNoControl = true;
                if (request.placedIn != null) Answering.giveBackControl(this);
                if (loan != null) loan.close();
                tellAssistants(); // after that, because they may look at once
                current = null;
                LiveCall.ended();
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }, "ai-call").start();
        return START_NOT_STICKY;
    }

    /** As long as the AI has not answered a call, there is no screen of it to show the problem on; the phone just rings. */
    private void failed(String line, Exception error) {
        Log.e(TAG, "failed: " + error.getClass().getSimpleName());
        if (request.ring == null || request.toldToDial) problem(line);
    }

    private void call() throws IOException, RemoteException, GeneralSecurityException, InterruptedException {
        if (!HelperLink.state(this).isReady()) throw new IOException(getString(R.string.helper_lost));
        loan = HelperLink.ask(this);
        String key = request.service.vault(this).load();
        boolean real = request.number != null;
        request.readable = Preferences.mayReadCalls(this);
        if (real && request.placedIn == null) request.person = new People(this).find(request.number);
        String instructions = Prompt.forCall(this, request.person, request.placedIn, request.task);
        // The AI comes first: a problem with it must not cost a phone call.
        try (AiConversation ai = new AiConversation(request.service.id, key, instructions, request.task)) {
            awaitReady(ai);
            ICallHelper helper = loan.get();
            if (helper == null) throw new IOException(getString(R.string.helper_lost));
            if (request.stopped) return;
            request.conversation = ai;
            if (request.placedIn != null && !awaitPlaced(ai, helper)) return;
            if (!talk(ai, helper, real)) return;
        }
        if (request.placedIn == null) loan.close(); // the rest needs only the AI
        summarize(key, request.task);
    }

    /** The user chooses somebody in the other app and calls them. False when there is no call that the AI could take over. */
    private boolean awaitPlaced(AiConversation ai, ICallHelper helper) throws IOException, RemoteException, InterruptedException {
        String app = request.placedIn.title;
        if (!Answering.settleControl(this, helper)) throw new IOException(getString(R.string.not_allowed));
        Handover handover = Handover.begin(request.placedIn.app);
        try {
            LiveCall.choosing();
            note(getString(R.string.place_steps, app));
            showNotification(getString(R.string.place_now, app), true);
            Intent open = request.placedIn.open(this);
            if (open != null) startActivity(open); // Android allows it as long as the user is still looking at this app
            request.placed = handover.await(() -> !request.stopped && ai.isConnected() && helper.asBinder().isBinderAlive(), CHOSEN_WITHIN_MS);
        } finally {
            handover.stop();
        }
        if (request.placed != null) {
            String shown = Ring.nameIn(request.placed.getDetails());
            Log.i(TAG, "placed: somebody was picked=" + (request.person != null) + ", the app gives a name=" + !shown.isEmpty()); // never the name itself
            if (!isSomebodyElse(request.person, request.placedIn, shown)) return true;
            notTaken(getString(R.string.somebody_else, app, shown, request.person.name()));
            return false;
        }
        if (request.stopped) note(getString(R.string.place_cancelled));
        else if (!helper.asBinder().isBinderAlive()) notTaken(getString(R.string.place_helper_lost));
        else notTaken(getString(ai.isConnected() ? R.string.nothing_placed : R.string.place_ai_lost));
        return false;
    }

    /** The AI knows what one person may be told, so it does not talk to another.
     *  @param chosen null when the user has not said whom they call
     *  @param shown the name that the app gives; not every app tells it */
    static boolean isSomebodyElse(People.Person chosen, OtherApp app, String shown) {
        return chosen != null && !shown.isEmpty() && !chosen.has(app.caller(shown));
    }

    /**
     * Whether the helper has taken over the call that the user has placed. Only from then on is it a call of the app, which has to end.
     * Before that, and whenever anything goes wrong here, it belongs to the user and nobody ends it.
     */
    private boolean isTaken(ICallHelper helper, ParcelFileDescriptor toUs, ParcelFileDescriptor fromUs) {
        String call = request.placed.getDetails().getId();
        try {
            boolean isTaken = !request.stopped && helper.takeAppCall(request.id, call, request.placedIn.app, toUs, fromUs, LONGEST_TALK_SECONDS);
            if (isTaken && !request.stopped) {
                request.mutedBefore = getSystemService(AudioManager.class).isMicrophoneMute();
                request.call = call;
                request.toldToDial = true;
                request.helper = helper; // last, because whoever hangs up looks at it first
                return true;
            }
            if (isTaken) helper.release(request.id);
        } catch (RemoteException gone) {
            Log.w(TAG, "the helper ended before it had the call"); // and gave the sound of the other app back with that
        }
        if (request.stopped) note(getString(R.string.place_cancelled));
        else notTaken(getString(R.string.not_taken, request.placedIn.title));
        return false;
    }

    /** The user is looking at the other app, and may believe that the AI is there. */
    private void notTaken(String why) {
        problem(why);
        tellAside(NOTIFICATION_NOT_TAKEN, getString(R.string.not_taken_title), why);
    }

    private String nameOfPlaced() {
        String name = Ring.nameIn(request.placed.getDetails());
        return name.isEmpty() ? request.placedIn.title : getString(R.string.app_call_from, request.placedIn.title, name);
    }

    /** Gets the AI ready while the phone rings. Until it is its turn nobody notices anything of that. */
    private void attend() throws IOException, RemoteException, GeneralSecurityException, InterruptedException {
        if (!HelperLink.state(this).isReady()) return; // before the AI hears of the call
        loan = HelperLink.ask(this);
        String key = request.service.vault(this).load();
        Answering wanted = request.ring.wanted();
        request.readable = Preferences.mayReadCalls(this); // looked at once, so that the notice and what is kept agree
        AiConversation.Words opening = Recitals.load(this, request.service, wanted.opening(this));
        AiConversation.Words notAvailable = Recitals.load(this, request.service, getString(R.string.not_available));
        if (opening == null || notAvailable == null) {
            Log.w(TAG, "the words are missing, so the phone just rings");
            tellNotReady();
            return;
        }
        String app = request.ring.app();
        String appName = app == null ? null : OtherApp.title(app);
        People people = new People(this);
        boolean hadName = !request.ring.callerName().isEmpty();
        People.Person person = app != null ? people.findCalling(OtherApp.of(app), request.ring.callerName()) : request.number.isEmpty() ? null : people.find(request.number);
        request.person = person;
        String topic = getString(R.string.answering_topic);
        String instructions = Prompt.forAnswering(this, request.service, person, wanted, appName, request.readable);
        try (AiConversation ai = new AiConversation(request.service.id, key, instructions, topic, opening, notAvailable)) {
            awaitReady(ai);
            ICallHelper helper = loan.get();
            if (helper == null) return;
            if (!request.ring.awaitTurn()) return;
            request.number = request.ring.number(); // may have come later
            String name = request.ring.callerName();
            if (app != null) Log.i(TAG, "call of an app: name at first=" + hadName + ", now=" + !name.isEmpty() + ", entry used=" + (person != null));
            if (app != null && person != null && !person.has(OtherApp.of(app).caller(name))) return; // it was somebody else's name before, so the phone just rings
            request.mutedBefore = getSystemService(AudioManager.class).isMicrophoneMute();
            request.call = request.ring.id();
            if (!(app == null ? helper.claimRinging(request.id, request.call) : helper.claimAppCall(request.id, request.call, app))) return;
            if (!request.ring.answer()) {
                helper.release(request.id);
                return;
            }
            String who = app != null ? name.isEmpty() ? getString(R.string.app_call, appName) : getString(R.string.app_call_from, appName, name)
                    : request.number.isEmpty() ? getString(R.string.hidden_number) : person == null ? request.number : person.name();
            request.key = LiveCall.begin(who, true);
            isKnown = person != null;
            if (app != null && person != null) note(getString(R.string.entry_used, person.name()));
            request.conversation = ai;
            showNotification(R.string.call_answered, true);
            try {
                talk(ai, helper, true);
            } catch (IOException | RemoteException error) {
                failed(getString(R.string.ended_by_sound), error); // what the caller has said until then is kept
                ai.finish(this); // unless their last words were that they do not agree
            }
        }
        loan.close(); // the rest needs only the AI
        if (isObjected) LiveCall.forgetWords(getString(R.string.caller_objected));
        summarize(key, getString(R.string.answering_task));
        if (!request.takenOver) tellUser();
    }

    private void awaitReady(AiConversation ai) throws IOException {
        try {
            ai.awaitReady(READY_TIMEOUT_SECONDS);
        } catch (IOException problem) {
            throw new IOException(explain(this, request.service, problem.getMessage()));
        }
    }

    /** The whole conversation until the line is clear. False when there is nothing to sum up. */
    private boolean talk(AiConversation ai, ICallHelper helper, boolean real) throws IOException, RemoteException, InterruptedException {
        ParcelFileDescriptor[] fromCall = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor[] toCall = ParcelFileDescriptor.createPipe();
        Line line = null;
        AiConversation.End end = null;
        int outcome = ICallHelper.PENDING;
        try (ParcelFileDescriptor heard = fromCall[0];
             OutputStream spoken = new ParcelFileDescriptor.AutoCloseOutputStream(toCall[1])) {
            try (ParcelFileDescriptor theirs = fromCall[1]; ParcelFileDescriptor theirsToo = toCall[0]) {
                // The helper gets its own copies; the pipes only report the end once ours are closed.
                if (request.ring != null) {
                    request.helper = helper; // the call is ours already, so it has to be ended in any case
                    helper.joinCall(request.id, theirs, theirsToo, LONGEST_ANSWERED_SECONDS);
                    request.toldToDial = true;
                } else if (request.placed != null) {
                    if (!isTaken(helper, theirs, theirsToo)) return false;
                    LiveCall.rename(nameOfPlaced());
                    showNotification(R.string.call_running, true);
                } else if (real) {
                    request.mutedBefore = getSystemService(AudioManager.class).isMicrophoneMute();
                    // In this order nothing gets lost: whoever hangs up from here on reaches the helper, which
                    // then refuses to dial, and whoever did so before is noticed in the next line.
                    request.helper = helper;
                    if (request.stopped) return false;
                    helper.startCall(request.id, request.number, theirs, theirsToo, LONGEST_TALK_SECONDS);
                    request.toldToDial = true;
                } else {
                    note(getString(R.string.dry_run_started));
                    helper.startDryRun(request.id, theirs, theirsToo);
                }
            }
            if (request.ring == null) LiveCall.calling();
            if (real && request.readable) {
                String with = request.ring != null ? null : request.placed != null ? nameOfPlaced() : AssistantTools.nameFor(request.number, new People(this).all());
                new Thread(() -> {
                    if (request.ring != null || isPlaced(helper)) Assistants.get(this).callStarted(request.key, with);
                }, "begun").start();
            }

            end = ai.run(heard, spoken, () -> !request.stopped, this);
            if (!real) {
                if (end == AiConversation.End.CALL_OVER) reportDryRun(helper);
                return false;
            }
            stopRinging();
            LiveCall.hungUp();
            // Before the helper notices the end of the sound, because it can only end the call in front.
            if (!request.takenOver) CallWatch.disconnect(request.call);
            spoken.close();
            outcome = outcome(request);
            if (outcome == ICallHelper.UNTRACEABLE) problem(getString(R.string.untraceable)); // the user has to act at once
            line = endCall(this, request);
            if (line != Line.HANDED_OVER && line != Line.TAKEN_OVER) note(getString(why(end, outcome)));
        } finally {
            request.conversation = null;
            stopRinging();
            if (line == null && request.helper != null) line = endCall(this, request);
            if (line != null) tell(line);
            request.ending = ending(request, end, outcome, line);
            request.settled = line != null && line != Line.NOT_CLEAR;
        }
        // A recording with words that nobody could read may hold an objection.
        if (!ai.finish(this) && recorder != null) recorder.discard();
        LiveCall.dropSilent();
        return true;
    }

    /** Waits until the call that the helper was told to place shows up on the phone. False when it does not: refused, or stopped before. */
    private boolean isPlaced(ICallHelper helper) {
        try {
            for (long end = SystemClock.elapsedRealtime() + PLACED_WITHIN_MS; SystemClock.elapsedRealtime() < end; SystemClock.sleep(200)) {
                if (request.stopped || current != request) return false;
                if (helper.getCall(request.id) != null) return true;
            }
        } catch (RemoteException gone) {
            // Then there is nothing to follow either.
        }
        return false;
    }

    private void tell(Line line) {
        switch (line) {
            case CLEAR -> note(getString(R.string.line_clear));
            case HANDED_OVER -> note(getString(R.string.line_handed_over));
            case TAKEN_OVER -> note(getString(R.string.line_taken_over));
            case ENDED_WITHOUT_HELPER -> note(getString(R.string.line_ended_without_helper));
            case NOT_CLEAR -> problem(getString(R.string.line_not_clear));
        }
    }

    /** For the assistant that has asked for the call. Whatever is not certain is called so, or it might ask for the call again.
     *  @param end null after a problem */
    private static String ending(Request request, AiConversation.End end, int outcome, Line line) {
        if (!request.toldToDial) return request.stopped ? "The user stopped the call before it was dialed." : NOT_PLACED;
        if (outcome == ICallHelper.UNTRACEABLE || line == Line.NOT_CLEAR) {
            return "Not certain. The call may have been dialed and may still be going on, so the user has to look at their phone. Do not ask for it again before that.";
        }
        if (line == Line.HANDED_OVER) return "The call was left to the user, who may still be in it.";
        if (LiveCall.snapshot().talkMs() > 0) {
            return end == null || end == AiConversation.End.CONNECTION_LOST ? "They talked, but the call was cut off by a problem." : "They talked.";
        }
        if (end == AiConversation.End.STOPPED) return "The user stopped the call before anybody answered.";
        return switch (outcome) {
            case ICallHelper.NOT_ANSWERED -> "Nobody answered.";
            case ICallHelper.BUSY -> "Not dialed, because there was another call on the phone.";
            case ICallHelper.REFUSED, ICallHelper.UNREADABLE, ICallHelper.NOT_PLACED -> NOT_PLACED;
            default -> "The call was ended by a problem before anybody answered.";
        };
    }

    private static int why(AiConversation.End end, int outcome) {
        return switch (end) {
            case ENDED_BY_AI -> R.string.ended_by_ai;
            case CONNECTION_LOST -> R.string.ended_by_lost_ai;
            case STOPPED -> R.string.ended_by_you;
            case CALL_OVER -> switch (outcome) {
                case ICallHelper.REFUSED -> R.string.refused;
                case ICallHelper.BUSY -> R.string.refused_busy;
                case ICallHelper.UNREADABLE -> R.string.refused_unreadable;
                case ICallHelper.NOT_PLACED -> R.string.not_placed;
                case ICallHelper.NOT_ANSWERED -> R.string.not_answered;
                case ICallHelper.UNTRACEABLE -> R.string.not_joined;
                case ICallHelper.ANSWERED -> R.string.ended_by_call;
                case ICallHelper.TIME_LIMIT -> R.string.ended_by_time;
                case ICallHelper.SOUND_FAILED -> R.string.ended_by_sound;
                case ICallHelper.LOST_SIGHT -> R.string.ended_by_doubt;
                default -> R.string.helper_gone_in_call;
            };
        };
    }

    /** The call is over by now, so problems from here on only cost the summary. */
    private void summarize(String key, String task) {
        LiveCall.Snapshot call = LiveCall.snapshot();
        String transcript = Prompt.transcript(this, call.entries());
        boolean talked = call.entries().stream().anyMatch(entry -> entry.kind() == LiveCall.Kind.OTHER);
        CallResult result = null;
        LiveCall.ended();
        showNotification(R.string.call_summing_up, false);
        if (talked) {
            LiveCall.outcome(LiveCall.Outcome.WORKING, null);
            try {
                result = Summarizer.summarize(request.service, key, task, transcript);
                LiveCall.outcome(LiveCall.Outcome.READY, result);
            } catch (IOException | RuntimeException error) {
                Log.e(TAG, "no summary: " + error.getClass().getSimpleName());
                LiveCall.outcome(LiveCall.Outcome.FAILED, null);
            }
        }
        byte[] recording = null;
        try {
            if (recorder != null) recording = recorder.finish();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        if (recorder != null && recording == null && !isObjected) problem(getString(R.string.not_recorded));
        // The user has not heard an answered call, and the opening says that it is kept.
        if (Preferences.keepCalls(this) || request.ring != null) {
            long time = System.currentTimeMillis();
            PastCalls calls = new PastCalls(this);
            try {
                if (recording != null) calls.saveRecording(time, recording);
                PastCalls.PastCall kept = new PastCalls.PastCall(time, request.ring != null, call.who(), request.number, task, call.talkMs(),
                        call.cost() + (result == null ? 0 : result.cost()), result, call.entries(), request.urgent, mayBeRead(),
                        request.errand == null ? null : new PastCalls.Asked(request.errand.id(), request.errand.assistant(), request.errand.by(), request.ending), request.service);
                calls.save(kept);
                request.keptAs = time;
                request.kept = kept;
            } catch (IOException error) {
                calls.delete(time);
                problem(getString(R.string.not_kept));
            }
        }
    }

    /** So that they can remind the user. Whoever has taken a call over was there. */
    private void tellAssistants() {
        if (request.kept == null || !request.kept.readable() || request.takenOver) return;
        try {
            Assistants.get(this).callEnded(request.kept, TELL_WITHIN_MS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException error) {
            Log.e(TAG, "assistants not told: " + error.getClass().getSimpleName()); // the call still has to be cleared away
        }
    }

    /** Whether assistants may read this call. A caller has to have been told so, and must not have objected. */
    private boolean mayBeRead() {
        return request.readable && !isObjected && (request.ring == null || request.told);
    }

    /** For as long as the core lets the caller wait. The reason is the word of a stranger, so it is not shown on the lock screen. */
    private void ringForUser(String reason) {
        LiveCall.urgent(reason);
        request.urgent = true;
        note(getString(R.string.urgent_rings)); // without the reason: if the caller objects later, only their own words are deleted
        if (ringer == null) ringer = new Ringer(this, isKnown || request.ring.wanted().ringsAlways());
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL_URGENT, getString(R.string.channel_urgent), NotificationManager.IMPORTANCE_HIGH);
        channel.setSound(null, null); // the ringer does that
        manager.createNotificationChannel(channel);
        PendingIntent open = PendingIntent.getActivity(this, 4, new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        String who = Look.phoneNumber(LiveCall.snapshot().who());
        Notification hidden = new Notification.Builder(this, CHANNEL_URGENT).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.urgent_title)).build();
        manager.notify(NOTIFICATION_URGENT, new Notification.Builder(this, CHANNEL_URGENT).setSmallIcon(R.drawable.ic_notification)
                .setColor(getColor(R.color.accent)).setCategory(Notification.CATEGORY_CALL).setOngoing(true)
                .setContentTitle(getString(R.string.urgent_from, who)).setContentText(reason).setStyle(new Notification.BigTextStyle().bigText(reason))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(hidden).setContentIntent(open).setFullScreenIntent(open, true)
                .addAction(action(ACTION_TAKE_OVER, 3, R.string.take_over)).addAction(action(ACTION_REFUSE, 5, R.string.refuse)).build());
    }

    private void stopRinging() {
        LiveCall.urgent(null);
        if (ringer != null) ringer.stop();
        ringer = null;
        getSystemService(NotificationManager.class).cancel(NOTIFICATION_URGENT);
    }

    private Notification.Action action(String name, int number, int label) {
        PendingIntent intent = PendingIntent.getService(this, number, new Intent(this, CallService.class).setAction(name), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, getString(label), intent).build();
    }

    /** The user relies on the AI, but a new version of the app has other words. They are spoken when the app is opened. */
    private void tellNotReady() {
        tellAside(NOTIFICATION_NOT_READY, getString(R.string.words_missing_title), getString(R.string.words_missing));
    }

    /** For somebody who is not looking at this app. */
    private void tellAside(int id, String title, String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_ANSWERED, getString(R.string.channel_answered), NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        manager.notify(id, new Notification.Builder(this, CHANNEL_ANSWERED).setSmallIcon(R.drawable.ic_notification).setColor(getColor(R.color.accent))
                .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).build());
    }

    /** The user was not there, so they have to hear of the call. What it was about is not shown on the lock screen. */
    private void tellUser() {
        LiveCall.Snapshot call = LiveCall.snapshot();
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_ANSWERED, getString(R.string.channel_answered), NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        String what = isObjected ? getString(R.string.caller_objected) : call.result() == null ? getString(R.string.answered_without_result) : call.result().conclusion();
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ANSWERED).setSmallIcon(R.drawable.ic_notification)
                .setColor(getColor(R.color.accent)).setContentIntent(open).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(new Notification.Builder(this, CHANNEL_ANSWERED).setSmallIcon(R.drawable.ic_notification)
                        .setContentTitle(getString(R.string.answered_title)).build());
        builder.setContentTitle(getString(R.string.answered_by_ai, Look.phoneNumber(call.who()))).setContentText(what)
                .setStyle(new Notification.BigTextStyle().bigText(what));
        manager.notify((int) (request.id >>> 20), builder.build());
    }

    /** Puts a reason from the core into words. */
    static String explain(Context context, AiService service, String reason) {
        String detail = reason.substring(reason.indexOf(':') + 1).strip();
        if (reason.equals("key_rejected")) return context.getString(R.string.problem_key, service.title);
        if (reason.equals("not_as_given")) return context.getString(R.string.problem_words);
        if (reason.equals("not_ready")) return context.getString(R.string.problem_not_ready);
        if (reason.equals("too_slow")) return context.getString(R.string.problem_slow);
        if (reason.equals("service: insufficient_quota")) return context.getString(R.string.problem_quota, service.title);
        if (reason.equals("service: rate_limit_exceeded")) return context.getString(R.string.problem_rate, service.title);
        return context.getString(reason.startsWith("connection:") ? R.string.problem_connection : R.string.problem_service, detail);
    }

    private void reportDryRun(ICallHelper helper) throws RemoteException, InterruptedException {
        for (int i = 0; i < 20; ++i) {
            String log = helper.getLog().strip();
            String last = log.substring(log.lastIndexOf('\n') + 1);
            if (last.startsWith("dry run: ")) {
                boolean heard = !last.endsWith("peak=0%");
                if (heard) note(getString(R.string.dry_run_ok));
                else problem(getString(R.string.dry_run_silent));
                return;
            }
            Thread.sleep(200);
        }
        problem(getString(R.string.dry_run_silent));
    }

    @Override
    public void onAnswered() {
        LiveCall.answered();
        if (request.placed != null) LiveCall.rename(nameOfPlaced()); // the other app may tell it only now
        if (request.ring != null || request.placed != null) return;
        try {
            request.call = request.helper == null ? null : request.helper.getCall(request.id);
        } catch (RemoteException gone) {
            // Noticed soon enough by itself; the call then ends without its id.
        }
    }

    @Override
    public void onLevels(int heard, int spoken) {
        request.lastSoundAt = SystemClock.elapsedRealtime();
        LiveCall.levels(heard, spoken);
    }

    @Override
    public void onSound(byte[] heard, byte[] spoken) {
        if (isObjected) return;
        if (recorder != null) recorder.add(heard, spoken);
        else if (mayRecord) recorder = new Recorder(); // from the next frame on: this one began before the opening was over
    }

    @Override
    public void onNews(String topic, String item, String text) {
        switch (topic) {
            case "ai" -> LiveCall.said(LiveCall.Kind.AI, item, text);
            case "interrupted" -> LiveCall.interrupted(item);
            case "other", "heard" -> LiveCall.said(LiveCall.Kind.OTHER, item, text);
            case "ending" -> stopRinging(); // the goodbye follows
            case "open" -> {
                request.told = true;
                mayRecord = request.ring.wanted().records();
            }
            case "objection" -> {
                stopRinging();
                isObjected = true;
                request.objected = true;
                if (recorder != null) recorder.discard();
            }
            case "put_through" -> ringForUser(text);
            case "not_available" -> {
                stopRinging();
                note(getString(R.string.urgent_not_taken));
            }
            case "guided" -> LiveCall.note(LiveCall.Kind.GUIDE, getString(R.string.guided, item, text));
            case "wrapped_up" -> note(getString(R.string.wrapped_up, item));
            case "cost" -> LiveCall.cost(Double.parseDouble(text));
            default -> problem(explain(this, request.service, text));
        }
    }

    private static void note(String line) {
        LiveCall.note(LiveCall.Kind.NOTE, line);
    }

    private static void problem(String line) {
        LiveCall.note(LiveCall.Kind.PROBLEM, line);
    }

    private void showNotification(int title, boolean canHangUp) {
        showNotification(getString(title), canHangUp);
    }

    private void showNotification(String title, boolean canHangUp) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.channel_call), NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification).setColor(getColor(R.color.accent))
                .setContentTitle(title).setContentIntent(open).setOngoing(true);
        boolean isWaiting = request != null && request.placedIn != null && request.placed == null;
        if (canHangUp && request != null && (request.ring != null || request.placed != null)) builder.addAction(action(ACTION_TAKE_OVER, 3, R.string.take_over));
        if (canHangUp) builder.addAction(action(ACTION_HANG_UP, 1, isWaiting ? R.string.cancel : R.string.hang_up));
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION, notification);
        }
    }
}
