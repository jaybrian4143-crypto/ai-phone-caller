package dev.aiphonecaller;

import android.os.Bundle;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Switch;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** What the AI should know about one person: who it is, what they may be told, and how to talk to them. */
public final class PersonActivity extends Page {
    /** The id of an existing person. */
    static final String ID = "id";

    /** A number or a name in another app for a new entry, handed over inside the process so that it does not pass through the system. */
    private static String newNumber = "";

    private static final int TEXT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;

    private People people;
    private People.Person person;
    private EditText name;
    private EditText numbers;
    private final Map<OtherApp, EditText> names = new EnumMap<>(OtherApp.class);
    private Switch whenCalling;
    private EditText mayKnow;
    private EditText wishes;

    /** @param who a number, or somebody in another app */
    static void prepareNew(String who) {
        newNumber = who;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.person_title));
        people = new People(this);
        String id = getIntent().getStringExtra(ID);
        try {
            person = people.all().stream().filter(known -> known.id().equals(id)).findFirst().orElse(null);
        } catch (IOException unreadable) {
            label(content, getString(R.string.not_loaded)); // saving now would overwrite what is there
            return;
        }
        boolean known = person != null;
        if (!known) person = People.Person.unknown(newNumber);
        newNumber = "";
        name = field(content, R.id.person_name, R.string.name_label, R.string.name_text, 0, TEXT, person.name());
        // The input type for phone numbers does not let line breaks through.
        numbers = field(content, R.id.person_numbers, R.string.numbers_label, R.string.numbers_text, 0,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, String.join("\n", person.numbers()));
        for (OtherApp app : OtherApp.values()) {
            String shown = person.callers().stream().map(app::nameIn).filter(Objects::nonNull).findFirst().orElse("");
            if (shown.isEmpty() && app.open(this) == null) continue; // not on this phone
            names.put(app, field(content, app.nameId, getString(R.string.app_name_label, app.title), getString(R.string.app_name_text), 0,
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, shown));
        }
        if (!names.isEmpty()) whenCalling = toggle(content, R.id.person_when_calling, R.string.when_calling, R.string.when_calling_text, person.whenCalling());
        mayKnow = field(content, R.id.person_may_know, R.string.may_know_label, R.string.may_know_text, R.string.may_know_hint, TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, person.mayKnow());
        wishes = field(content, R.id.person_wishes, R.string.wishes_label, R.string.wishes_text, R.string.wishes_hint, TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, person.wishes());
        mainButton(R.string.save, this::save);
        if (known) quietButton(content, R.string.delete_person, () -> confirm(getString(R.string.delete_person_question, person.name()), R.string.delete, this::delete));
    }

    private void save() {
        String called = name.getText().toString().strip();
        List<String> own = People.split(numbers.getText().toString());
        if (called.isEmpty()) {
            name.requestFocus();
            tell(getString(R.string.name_missing));
            return;
        }
        List<String> callers = new ArrayList<>();
        names.forEach((app, field) -> {
            String shown = OtherApp.clean(field.getText().toString());
            if (!shown.isEmpty()) callers.add(app.caller(shown));
        });
        if (own.isEmpty() && callers.isEmpty() || !own.stream().allMatch(People::isComplete)) {
            numbers.requestFocus();
            tell(getString(R.string.numbers_invalid));
            return;
        }
        try {
            for (String who : Stream.concat(own.stream(), callers.stream()).toList()) {
                People.Person other = people.all().stream().filter(one -> !one.id().equals(person.id()) && one.has(who)).findFirst().orElse(null);
                if (other != null) {
                    tell(getString(OtherApp.isCaller(who) ? R.string.app_name_taken : R.string.number_taken, other.name()));
                    return;
                }
            }
            people.save(new People.Person(person.id(), called, own, callers, whenCalling != null && whenCalling.isChecked() && !callers.isEmpty(), mayKnow.getText().toString().strip(), wishes.getText().toString().strip()));
            finish();
        } catch (IOException error) {
            tell(getString(R.string.not_stored));
        }
    }

    private void delete() {
        try {
            people.delete(person.id());
            finish();
        } catch (IOException error) {
            tell(getString(R.string.not_stored));
        }
    }
}
