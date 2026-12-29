package dev.aiphonecaller;

import android.content.Context;
import android.telephony.PhoneNumberUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The people behind the numbers and behind the names in other apps, each with what the AI may tell them and how it should talk to them.
 * The AI gets the entry of the person it is talking to and no other.
 */
final class People {
    /** @param callers their names in other apps, as {@link OtherApp#caller} writes them. The other party chooses such a name, so anybody can have it.
     *  @param whenCalling whether the AI goes by this entry as well when somebody with such a name calls
     *  @param mayKnow what the AI may tell this person
     *  @param wishes what the AI should keep in mind when talking to them */
    record Person(String id, String name, List<String> numbers, List<String> callers, boolean whenCalling, String mayKnow, String wishes) {
        /** @param who a number, or somebody in another app */
        static Person unknown(String who) {
            boolean isCaller = OtherApp.isCaller(who);
            return new Person(UUID.randomUUID().toString(), "", who.isEmpty() || isCaller ? List.of() : List.of(who), isCaller ? List.of(who) : List.of(), false, "", "");
        }

        /** @param who a number, or somebody in another app. A name is never taken for a number, whatever it looks like. */
        boolean has(String who) {
            return OtherApp.isCaller(who) ? callers.contains(who) : numbers.stream().anyMatch(own -> isSame(own, who));
        }

        /** Whether the user can choose them to call them in this app. */
        boolean isIn(OtherApp app) {
            return callers.stream().anyMatch(caller -> app.nameIn(caller) != null);
        }
    }

    private final SecretFile file;

    People(Context context) {
        file = new SecretFile(context, "people");
    }

    synchronized List<Person> all() throws IOException {
        JSONArray stored = file.read();
        List<Person> people = new ArrayList<>();
        for (int i = 0; i < stored.length(); ++i) {
            JSONObject entry = stored.optJSONObject(i);
            people.add(new Person(entry.optString("id"), entry.optString("name"), texts(entry.optJSONArray("numbers")), texts(entry.optJSONArray("callers")),
                    entry.optBoolean("whenCalling"), entry.optString("mayKnow"), entry.optString("wishes")));
        }
        people.sort(Comparator.comparing(Person::name));
        return people;
    }

    private static List<String> texts(JSONArray stored) {
        List<String> texts = new ArrayList<>();
        for (int i = 0; stored != null && i < stored.length(); ++i) texts.add(stored.optString(i));
        return texts;
    }

    /** The person with this number, or with this name in another app, or null. */
    Person find(String who) throws IOException {
        return all().stream().filter(person -> person.has(who)).findFirst().orElse(null);
    }

    /** Whose entry the AI goes by when somebody with this name calls in that app, or null. */
    Person findCalling(OtherApp app, String name) throws IOException {
        if (app == null || name.isEmpty()) return null;
        Person person = find(app.caller(name));
        return person != null && person.whenCalling() ? person : null;
    }

    synchronized void save(Person changed) throws IOException {
        List<Person> people = all();
        people.removeIf(person -> person.id().equals(changed.id()));
        people.add(changed);
        store(people);
    }

    synchronized void delete(String id) throws IOException {
        List<Person> people = all();
        people.removeIf(person -> person.id().equals(id));
        store(people);
    }

    private void store(List<Person> people) throws IOException {
        JSONArray list = new JSONArray();
        try {
            for (Person person : people) {
                list.put(new JSONObject().put("id", person.id()).put("name", person.name()).put("numbers", new JSONArray(person.numbers()))
                        .put("callers", new JSONArray(person.callers())).put("whenCalling", person.whenCalling())
                        .put("mayKnow", person.mayKnow()).put("wishes", person.wishes()));
            }
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
        file.write(list);
    }

    /** Also when one of them is written with the country code. */
    static boolean isSame(String first, String second) {
        String a = digits(first);
        String b = digits(second);
        return !a.isEmpty() && (a.equals(b) || PhoneNumberUtils.areSamePhoneNumber(a, b, "TW"));
    }

    /** The numbers in a text, one per line or with commas in between. */
    static List<String> split(String text) {
        return Arrays.stream(text.split("[\\n,，、;；]")).map(People::digits).filter(line -> !line.isEmpty()).distinct().collect(Collectors.toList());
    }

    /** Digits only, with an optional plus sign in front. */
    static String digits(String number) {
        return number.replaceAll("[\\s()./-]", "");
    }

    static boolean isComplete(String digits) {
        return digits.matches("\\+?[0-9]{8,15}");
    }
}
