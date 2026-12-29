package dev.aiphonecaller;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import dev.aiphonecaller.core.AiConversation;
import dev.aiphonecaller.core.AssistantDesk;
import dev.aiphonecaller.core.Core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * The personal assistants of the user: who is connected, and what they get. Lives in the main process. The rules are in
 * core/src/assistants.rs; this class keeps the state and runs the tools.
 */
final class Assistants {
    private static final String TAG = "AiCallAssistants";

    /** @param seen when it was here last, about
     *  @param places where it wants to be told when a call begins */
    record Assistant(String id, String name, long since, long seen, List<Place> places) {}

    /** @param id the subscription
     *  @param afterwards whether it is for the end of calls, not for the beginning
     *  @param allowed whether the user has chosen this one */
    record Place(String id, String host, boolean afterwards, boolean allowed) {}

    /** @param step one of those in tunnel.go; empty as long as nothing is known
     *  @param login the page of Tailscale to log in on, or empty
     *  @param problem in the words of Tailscale, or empty */
    record State(String step, String login, String problem) {}

    private static Assistants instance;

    private final Context context;
    private final SecretFile file;
    private State state = new State("", "", "");
    private String origin = "";
    private AssistantDesk desk;
    private boolean isUnreadable;
    /** Those that are waiting for news of a call. Every one of them keeps a carrier of the tunnel busy. */
    private final Set<String> watching = new HashSet<>();
    private static final int MOST_WATCHING = 3;

    /** For `get`, and for trying things out. */
    Assistants(Context context) {
        this.context = context.getApplicationContext();
        file = new SecretFile(this.context, "assistants");
    }

    static synchronized Assistants get(Context context) {
        if (instance == null) instance = new Assistants(context);
        return instance;
    }

    /** Makes the phone reachable or ends that, as the user has chosen. */
    static void apply(Context context) {
        Intent link = new Intent(context, LinkService.class);
        if (Preferences.assistants(context)) context.startForegroundService(link);
        else context.stopService(link);
    }

    synchronized void turn(boolean on) {
        Preferences.assistants(context, on);
        if (!on) {
            state = new State("", "", "");
            if (desk != null) {
                desk.abortSignIns();
                desk.withdraw();
            }
            ErrandNotice.clean(context, waiting());
        }
        apply(context);
    }

    synchronized State state() {
        return state;
    }

    /** What the user gives to an assistant, or empty as long as there is none. */
    synchronized String address() {
        return desk == null ? "" : desk.address();
    }

    /** True when the list of connected assistants cannot be read. Nobody gets in then. */
    synchronized boolean isUnreadable() {
        return isUnreadable;
    }

    /** Reading may have failed only for a moment. */
    synchronized void tryAgain() {
        if (isUnreadable) open();
    }

    synchronized List<Assistant> connected() {
        List<Assistant> all = new ArrayList<>();
        if (desk == null) return all;
        JSONArray list = desk.connected();
        for (int i = 0; i < list.length(); ++i) {
            JSONObject one = list.optJSONObject(i);
            List<Place> places = new ArrayList<>();
            JSONArray news = one.optJSONArray("news");
            for (int j = 0; news != null && j < news.length(); ++j) {
                JSONObject place = news.optJSONObject(j);
                places.add(new Place(place.optString("id"), place.optString("host"), CALL_ENDED.equals(place.optString("event")), place.optBoolean("allowed")));
            }
            all.add(new Assistant(one.optString("id"), one.optString("name"), one.optLong("since"), one.optLong("seen"), places));
        }
        return all;
    }

    synchronized void openWindow() {
        if (desk != null) desk.openWindow();
    }

    synchronized void closeWindow() {
        if (desk != null) desk.closeWindow();
    }

    synchronized AssistantDesk.Entry enterCode(String code) {
        return desk == null ? new AssistantDesk.Entry("closed", "", "", "") : desk.enterCode(code);
    }

    synchronized boolean decide(String signIn, boolean allow) {
        return desk != null && desk.decide(signIn, allow);
    }

    /** @return false when it could not be stored; the assistant is still connected then */
    synchronized boolean disconnect(String id) {
        boolean isDone = desk != null && desk.disconnect(id);
        ErrandNotice.clean(context, waiting()); // what it has asked for is gone with it
        return isDone;
    }

    /** @return false when it could not be stored */
    synchronized boolean tellAboutCalls(Place place, boolean tell) {
        return desk != null && desk.choose(place.id(), tell);
    }

    /** The names of events.rs. */
    static final String CALL_STARTED = "call.started";
    static final String CALL_ENDED = "call.ended";

    /**
     * Wakes up the assistants that the user has chosen, all at the same time, so that they can follow the call with watch_call.
     * They learn that there is a call, and nothing of what is said. Returns at once.
     *
     * @param with whom the AI calls, or null for a call that comes in: the caller has not heard the opening yet
     */
    void callStarted(String call, String with) {
        try {
            JSONObject data = new JSONObject().put("call", call).put("direction", with == null ? "incoming" : "outgoing");
            if (with != null) data.put("with", with);
            tellAll(CALL_STARTED, "evt_" + call, data);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Tells the assistants that the user has chosen for it that the result of a call is there, so that they can remind the user. Nothing that was
     * said, not even why it was urgent. Waits until they know, but not longer than this many ms: without the call Android may stop the app at any time.
     *
     * @param call one that they may read, as it is kept
     */
    void callEnded(PastCalls.PastCall call, long longestMs) throws InterruptedException {
        List<Thread> letters;
        try {
            letters = tellAll(CALL_ENDED, "evt_ended_" + call.time(), new JSONObject().put("call_id", String.valueOf(call.time()))
                    .put("direction", call.incoming() ? "incoming" : "outgoing").put("with", AssistantTools.with(call, new People(context).all())).put("urgent", call.urgent()));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        } catch (IOException unreadable) {
            return; // whom the call was with cannot be told
        }
        long until = SystemClock.elapsedRealtime() + longestMs;
        for (Thread letter : letters) letter.join(Math.max(1, until - SystemClock.elapsedRealtime()));
    }

    /** One thread for each. */
    private List<Thread> tellAll(String kind, String event, JSONObject data) {
        List<Thread> letters = new ArrayList<>();
        if (!mayTell()) return letters;
        long now = System.currentTimeMillis();
        for (AssistantDesk.News one : announce(kind, event, data, now, null)) letters.add(new Thread(() -> tell(one, kind, event, data, now), "news"));
        ClaudeTask task = ClaudeTask.load(context);
        if (task != null && task.afterwards() == kind.equals(CALL_ENDED)) {
            letters.add(new Thread(() -> {
                try {
                    int status = task.start(new JSONObject(data.toString()).put("event", kind).toString());
                    Log.i(TAG, "task of Claude: status " + status);
                } catch (JSONException impossible) {
                    throw new IllegalStateException(impossible);
                }
            }, "news"));
        }
        letters.forEach(Thread::start);
        return letters;
    }

    private synchronized boolean mayTell() {
        return Preferences.assistants(context) && Preferences.mayReadCalls(context);
    }

    /** The letters are written here, under the lock, so there are none after the user has switched something off. */
    synchronized List<AssistantDesk.News> announce(String kind, String event, JSONObject data, long at, String only) {
        return desk == null || !mayTell() ? List.of() : desk.announce(kind, event, data, at, only);
    }

    /** Tries it three times. Later it would be of no use. */
    private void tell(AssistantDesk.News news, String kind, String event, JSONObject data, long at) {
        for (long wait = 1_000; ; wait *= 3) {
            int status = Core.post(news.letter(), new String[1]);
            Log.i(TAG, "news of a call: status " + status); // no address and no name
            if (status == 410) {
                synchronized (this) {
                    if (desk != null) desk.unsubscribe(news.subscription());
                }
            }
            if (status >= 200 && status < 300 || status == 410 || status == 413 || wait > 3_000) return;
            SystemClock.sleep(wait);
            List<AssistantDesk.News> again = announce(kind, event, data, at, news.subscription()); // the signature holds the time
            if (again.isEmpty()) return;
            news = again.get(0);
        }
    }

    // ------------------------------------------------------------------------------- what assistants ask for

    /** Whether assistants may ask for anything. The user allows each request by itself all the same. */
    synchronized void mayAskForCalls(boolean may) {
        Preferences.mayAskForCalls(context, may);
        if (!may && desk != null) desk.withdraw();
        ErrandNotice.clean(context, waiting());
    }

    /** Whether assistants may read calls that begin from now on. Under the lock, so that nothing is handed out afterwards. */
    synchronized void mayReadCalls(boolean may) {
        Preferences.mayReadCalls(context, may);
    }

    synchronized void mayGuideCalls(boolean may) {
        Preferences.mayGuideCalls(context, may);
    }

    /** False when this assistant waits already, or too many do. Otherwise {@link #stopWatching} has to follow. */
    synchronized boolean startWatching(String assistant) {
        return watching.size() < MOST_WATCHING && watching.add(assistant);
    }

    synchronized void stopWatching(String assistant) {
        watching.remove(assistant);
    }

    /** Hands a note to the AI in the present call. Under the lock, so that nothing gets through after the user has switched it off.
     *  @param call from watch_call, so that a note that comes late does not end up in the next one
     *  @param text null to end the call
     *  @return why not, in words for the assistant, or empty */
    synchronized String guide(AssistantDesk.Tool by, String call, String text, boolean atOnce) {
        if (desk == null || !Preferences.assistants(context) || !Preferences.mayGuideCalls(context)) return "The user has just switched this off.";
        String refused = desk.refusesNote(by.assistant(), text == null ? "end" : text);
        if (!refused.isEmpty()) return refused;
        boolean isDone = CallService.pass(context, call, new AiConversation.Note(by.who(), text, atOnce));
        return isDone ? "" : "This call is over or cannot be followed any more. Look with watch_call.";
    }

    /** Everything the user has to decide about. */
    synchronized List<AssistantDesk.Errand> waiting() {
        return desk == null ? List.of() : desk.waiting();
    }

    synchronized AssistantDesk.Asked ask(AssistantDesk.Tool by, String kind, String person, String number, String task) {
        // Looked at once more in here, so that nothing comes in after the user has switched it off.
        if (desk == null || !Preferences.assistants(context) || !Preferences.mayAskForCalls(context)) return new AssistantDesk.Asked("", "The user has just switched this off.");
        AssistantDesk.Asked asked = desk.ask(by, kind, person, number, task);
        waiting().stream().filter(one -> one.id().equals(asked.id())).forEach(one -> ErrandNotice.show(context, one));
        return asked;
    }

    /** The user has allowed this one call. What is returned is dialed; null when it is over, or allowed already. */
    synchronized AssistantDesk.Errand approve(String id) {
        return decided(desk -> desk.approve(id));
    }

    /** The call that was allowed could not begin; it waits for the user again. */
    synchronized void giveBack(String id) {
        if (desk != null) desk.giveBack(id);
    }

    synchronized void deny(String id) {
        decided(desk -> {
            desk.deny(id);
            return null;
        });
    }

    private AssistantDesk.Errand decided(Function<AssistantDesk, AssistantDesk.Errand> decision) {
        AssistantDesk.Errand errand = desk == null ? null : decision.apply(desk);
        ErrandNotice.clean(context, waiting());
        return errand;
    }

    /** @param call the time under which the call is kept, or 0 */
    synchronized void settle(String id, String outcome, long call) {
        if (desk != null) desk.settle(id, outcome, call);
    }

    synchronized AssistantDesk.Progress look(String assistant, String id) {
        return desk == null ? new AssistantDesk.Progress("unknown", "", "", 0) : desk.look(assistant, id);
    }

    synchronized void onState(String json) {
        if (!Preferences.assistants(context)) return; // the last words of a tunnel that is being closed
        try {
            JSONObject now = new JSONObject(json);
            String login = now.optString("login");
            // Only Tailscale's own page is ever opened.
            state = new State(now.getString("step"), login.startsWith("https://login.tailscale.com/") ? login : "", now.optString("error"));
            String current = now.optString("origin");
            if (current.startsWith("https://") && (desk == null || !current.equals(origin))) {
                origin = current;
                open();
            }
        } catch (JSONException impossible) {
            Log.w(TAG, "state is unreadable");
        }
    }

    /** Lets in whoever is stored, at the present address. Nobody, as long as that cannot be read. */
    private void open() {
        desk = null;
        String stored = "";
        String tools;
        try {
            tools = Prompt.raw(context, R.raw.assistant_tools);
            byte[] bytes = file.readBytes();
            if (bytes != null) stored = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            isUnreadable = true;
            Log.w(TAG, "the connected assistants cannot be read");
            return; // an empty list would be written over it
        }
        isUnreadable = false;
        desk = new AssistantDesk(origin, stored, tools, this::store);
    }

    /** @return false when it could not be kept; the desk takes the change back then */
    private boolean store(String assistants) {
        try {
            file.writeBytes(assistants.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException error) {
            Log.w(TAG, "the connected assistants are not stored");
            return false;
        }
    }

    /** Forgets everybody. The only way out when the list cannot be read any more. */
    synchronized void forgetAll() {
        file.delete();
        open(); // only offered when there is an address, see AssistantsActivity
    }

    /** The user may have switched something off while a tool was looking things up. */
    synchronized AssistantTools.Result stillAllowed(AssistantTools.Result result) {
        boolean may = Preferences.assistants(context) && switch (result.needs()) {
            case NOTHING -> true;
            case ASKING -> Preferences.mayAskForCalls(context);
            case READING -> Preferences.mayReadCalls(context);
        };
        if (!may) return AssistantTools.refused("The user has just switched this off.");
        // The other party may have objected in the meantime, or the user may have taken the call over.
        if (!result.call().isEmpty() && CallService.followed(result.call()) == null) return AssistantTools.refused("This call cannot be followed any more.");
        return result;
    }

    /** An assistant that uses another address by now is turned away before the user sees anything of it. The core names only scheme and host. */
    private static void noteRefusal(byte[] answer) {
        if (answer == null) return;
        try {
            JSONObject refused = new JSONObject(new String(answer, StandardCharsets.UTF_8));
            if (refused.optInt("status") != 400) return;
            String why = new JSONObject(new String(Base64.getDecoder().decode(refused.optString("body")), StandardCharsets.UTF_8)).optString("error_description");
            if (!why.isEmpty()) Log.w(TAG, "not registered: " + why);
        } catch (JSONException | IllegalArgumentException other) {
            // It was refused for another reason.
        }
    }

    byte[] handle(byte[] request) {
        AssistantDesk desk;
        AssistantDesk.Reply reply;
        synchronized (this) {
            if (!Preferences.assistants(context) || this.desk == null) return null;
            desk = this.desk;
            reply = desk.handle(request);
        }
        if (reply.letter() != null) {
            String[] answer = new String[1];
            int status = Core.post(reply.letter(), answer); // an assistant wants to hear of calls and names an address, which has to be proven
            synchronized (this) {
                return desk == this.desk ? desk.proven(reply.ticket(), status, status == 0 ? "" : answer[0]) : null;
            }
        }
        if (reply.tool() == null) {
            noteRefusal(reply.answer());
            return reply.answer();
        }
        // Outside of the lock: a tool may take its time.
        AssistantTools.Result result;
        try {
            result = new AssistantTools(context, this).run(reply.tool());
        } catch (RuntimeException error) {
            Log.e(TAG, "a tool has failed: " + error.getClass().getSimpleName()); // the text could hold what was asked
            result = AssistantTools.refused("Something went wrong on the phone.");
        }
        synchronized (this) {
            if (desk != this.desk) return null; // everybody was forgotten in the meantime
            AssistantTools.Result allowed = stillAllowed(result);
            return desk.toolDone(reply.ticket(), allowed.text(), allowed.isError());
        }
    }
}
