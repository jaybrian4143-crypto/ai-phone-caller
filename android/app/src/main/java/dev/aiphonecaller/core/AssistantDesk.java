package dev.aiphonecaller.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Who may come in and what they ask for, see Desk in core/src/assistants.rs. Not for use by two threads at once. */
public final class AssistantDesk {
    /** @param problem "closed", "wrong" or "too many", or empty when the code belongs to this sign-in */
    public record Entry(String problem, String signIn, String name, String host) {}

    /** @param assistant which connection it is
     *  @param who the name to show for it */
    public record Tool(String assistant, String who, String name, JSONObject arguments) {}

    /** The answer, or a tool to run before {@link #toolDone}, or a letter to send with {@link Core#post} before {@link #proven}. */
    public record Reply(long ticket, byte[] answer, Tool tool, String letter) {}

    /** Tells an assistant about a call.
     *  @param subscription whose it is
     *  @param letter for {@link Core#post} */
    public record News(String subscription, String letter) {}

    /** What an assistant has asked for, see core/src/errands.rs.
     *  @param kind "call", or "incoming" and "outgoing" for the greeting of such calls, which is the task then
     *  @param assistant its connection
     *  @param by what it is called
     *  @param person the saved name of whoever is to be called, or empty
     *  @param ends until when the user can allow it
     *  @param costly whether the number is abroad or charges extra */
    public record Errand(String id, String kind, String assistant, String by, String person, String number, String task, long ends, boolean costly) {
        public boolean isCall() {
            return kind.equals("call");
        }
    }

    /** @param refused why there is no id, in words for the assistant */
    public record Asked(String id, String refused) {}

    /** @param state "waiting", "denied", "expired", "calling", "done" or "unknown"
     *  @param call the time under which the call is kept, or 0 */
    public record Progress(String state, String kind, String outcome, long call) {}

    private static final String NOT_STORED = "not stored";
    /** These do not touch the connected assistants, so their answers hold even if those cannot be stored right now. */
    private static final Set<String> ABOUT_CALLS = Set.of("check note", "announce", "ask", "waiting", "approve", "give back", "deny", "withdraw", "settle", "look");

    private final long desk;
    private final Predicate<String> store;

    /** @param store keeps the connected assistants, which hold secrets, and says whether that has worked */
    public AssistantDesk(String origin, String stored, String tools, Predicate<String> store) {
        desk = Core.openDesk(origin, stored, tools);
        this.store = store;
    }

    public String address() {
        return run("overview", new JSONObject()).optString("address");
    }

    /** id, name, since and seen of each. */
    public JSONArray connected() {
        JSONArray all = run("overview", new JSONObject()).optJSONArray("assistants");
        return all == null ? new JSONArray() : all;
    }

    public void openWindow() {
        run("open window", new JSONObject());
    }

    public void closeWindow() {
        run("close window", new JSONObject());
    }

    public Entry enterCode(String code) {
        JSONObject found = run("enter code", with("code", code));
        return new Entry(found.optString("problem"), found.optString("sign_in"), found.optString("name"), found.optString("host"));
    }

    public boolean decide(String signIn, boolean allow) {
        return run("decide", with("sign_in", signIn, "allow", allow)).optBoolean("done");
    }

    /** Ends every sign-in that is under way, also one that the user has already allowed. */
    public void abortSignIns() {
        run("abort sign-ins", new JSONObject());
    }

    /** @return false when it could not be stored. The assistant is still connected then. */
    public boolean disconnect(String id) {
        return !run("disconnect", with("id", id)).optBoolean(NOT_STORED);
    }

    public Asked ask(Tool by, String kind, String person, String number, String task) {
        JSONObject found = run("ask", with("kind", kind, "assistant", by.assistant(), "by", by.who(), "person", person, "number", number, "task", task));
        return new Asked(found.optString("id"), found.optString("refused"));
    }

    public List<Errand> waiting() {
        List<Errand> all = new ArrayList<>();
        JSONArray list = run("waiting", new JSONObject()).optJSONArray("errands");
        for (int i = 0; list != null && i < list.length(); ++i) all.add(errand(list.optJSONObject(i)));
        return all;
    }

    /** Why this note for the AI in a call is refused, or empty. */
    public String refusesNote(String assistant, String note) {
        return run("check note", with("assistant", assistant, "note", note)).optString("refused", "Something went wrong on the phone.");
    }

    /** The user has allowed this one call. Null when it is over, or allowed already. */
    public Errand approve(String id) {
        JSONObject found = run("approve", with("id", id)).optJSONObject("errand");
        return found == null ? null : errand(found);
    }

    /** The call that was allowed could not begin; it waits for the user again. */
    public void giveBack(String id) {
        run("give back", with("id", id));
    }

    public void deny(String id) {
        run("deny", with("id", id));
    }

    /** Takes back everything that waits for the user. */
    public void withdraw() {
        run("withdraw", new JSONObject());
    }

    public void settle(String id, String outcome, long call) {
        run("settle", with("id", id, "outcome", outcome, "call", call));
    }

    public Progress look(String assistant, String id) {
        JSONObject found = run("look", with("assistant", assistant, "id", id));
        return new Progress(found.optString("state", "unknown"), found.optString("kind"), found.optString("outcome"), found.optLong("call"));
    }

    private static Errand errand(JSONObject one) {
        return new Errand(one.optString("id"), one.optString("kind"), one.optString("assistant"), one.optString("by"), one.optString("person"), one.optString("number"),
                one.optString("task"), one.optLong("ends"), one.optBoolean("costly"));
    }

    public Reply handle(byte[] request) {
        JSONObject asked;
        try {
            asked = new JSONObject(new String(request, StandardCharsets.UTF_8));
        } catch (JSONException nonsense) {
            return new Reply(0, null, null, null);
        }
        long ticket = asked.optLong("ticket");
        JSONObject found = run("request", with("request", asked));
        JSONObject letter = found.optJSONObject("prove");
        if (letter != null) return new Reply(ticket, null, null, letter.toString());
        JSONObject tool = found.optJSONObject("tool");
        if (tool == null) return new Reply(ticket, answer(found), null, null);
        JSONObject arguments = tool.optJSONObject("arguments");
        return new Reply(ticket, null, new Tool(tool.optString("assistant"), tool.optString("name"), tool.optString("tool"),
                arguments == null ? new JSONObject() : arguments), null);
    }

    /** What came back for the letter of a {@link Reply}. */
    public byte[] proven(long ticket, int status, String body) {
        return answer(run("proven", with("ticket", ticket, "status", status, "body", body)));
    }

    /** Whether news of calls go to this one place. False when that could not be stored. */
    public boolean choose(String subscription, boolean chosen) {
        return !run("choose", with("id", subscription, "chosen", chosen)).optBoolean(NOT_STORED);
    }

    /** Something has happened with a call. One letter for everybody who hears of that.
     *  @param kind one of the events in events.rs
     *  @param event names this very one to everybody, also when it is sent again
     *  @param at when it has happened
     *  @param only the one subscription that is tried again, or null */
    public List<News> announce(String kind, String event, JSONObject data, long at, String only) {
        JSONObject command = with("kind", kind, "event", event, "data", data, "at", at);
        List<News> all = new ArrayList<>();
        try {
            if (only != null) command.put("only", only);
            JSONArray letters = run("announce", command).optJSONArray("letters");
            for (int i = 0; letters != null && i < letters.length(); ++i) {
                all.add(new News(letters.getJSONObject(i).getString("subscription"), letters.getJSONObject(i).getJSONObject("letter").toString()));
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return all;
    }

    /** The address of this subscription is gone for good. */
    public void unsubscribe(String subscription) {
        run("unsubscribe", with("id", subscription));
    }

    public byte[] toolDone(long ticket, String text, boolean isError) {
        return answer(run("tool done", with("ticket", ticket, "text", text, "error", isError)));
    }

    private static byte[] answer(JSONObject found) {
        JSONObject answer = found.optJSONObject("answer");
        return answer == null ? null : answer.toString().getBytes(StandardCharsets.UTF_8);
    }

    private JSONObject run(String what, JSONObject command) {
        try {
            command.put("do", what).put("now", System.currentTimeMillis());
            JSONObject found = new JSONObject(send(command));
            if (!found.has("store") || store.test(found.getString("store"))) return found;
            // Taken back, and nothing is handed out: it would be worth nothing after a restart.
            send(new JSONObject().put("do", NOT_STORED));
            return ABOUT_CALLS.contains(what) ? found : new JSONObject().put(NOT_STORED, true);
        } catch (JSONException impossible) {
            return new JSONObject();
        }
    }

    private String send(JSONObject command) {
        return Core.deskCommand(desk, command.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject with(Object... pairs) {
        JSONObject command = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) command.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException impossible) {
            throw new IllegalArgumentException(impossible);
        }
        return command;
    }
}
