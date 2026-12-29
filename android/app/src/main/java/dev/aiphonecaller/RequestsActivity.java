package dev.aiphonecaller;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** For people who want to know, have or delete what is stored about them. */
public final class RequestsActivity extends Page {
    private static final int CHOOSE_FILE = 1;

    private EditText field;
    private LinearLayout found;
    /** Grows with every search and every change of the number, so that a late answer to an earlier one is not shown. */
    private int search;
    /** What the user has agreed to on this very screen, while they choose the place. Only in memory: without it nothing is exported. */
    private Agreed exporting;

    /** @param person the entry as it was on the screen, or null when none was shown */
    private record Agreed(String number, People.Person person) {}

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        exporting = (Agreed) getLastNonConfigurationInstance();
        title(getString(R.string.requests));
        label(content, getString(R.string.requests_intro));
        field = field(content, R.id.requests_number, R.string.requests_label, R.string.requests_label_text, 0, InputType.TYPE_CLASS_TEXT, "");
        field.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable text) {
                forget();
            }
        });
        found = new LinearLayout(this);
        found.setOrientation(LinearLayout.VERTICAL);
        content.addView(found);
        mainButton(R.string.requests_find, this::find);
    }

    /** For the screen that takes the place of this one, for example after the phone was turned. */
    @Override
    public Object onRetainNonConfigurationInstance() {
        return exporting;
    }

    private void forget() {
        ++search;
        if (found != null) found.removeAllViews();
    }

    private void find() {
        String typed = field.getText().toString().strip();
        String digits = People.digits(typed);
        if (typed.isEmpty()) {
            tell(getString(R.string.numbers_invalid));
            return;
        }
        // With "LINE：" in front it is a name even if it looks like a number. A name alone can be one of any app.
        List<String> meant = OtherApp.isCaller(typed) ? List.of(typed) : People.isComplete(digits) ? List.of(digits) : OtherApp.callers(typed);
        forget();
        int mine = search;
        new Thread(() -> {
            PastCalls store = new PastCalls(this);
            List<People.Person> people = people();
            List<String> known = meant.stream().filter(one -> !callsWith(store, one).isEmpty() || entry(people, one) != null).collect(Collectors.toList());
            if (known.size() > 1) { // perhaps two people, so nothing is done for both at once
                runOnUiThread(() -> {
                    if (mine == search) label(found, getString(R.string.requests_which, String.join("」「", known)));
                });
                return;
            }
            String number = known.isEmpty() ? meant.get(0) : known.get(0);
            List<PastCalls.PastCall> calls = callsWith(store, number);
            long recordings = calls.stream().filter(call -> store.hasRecording(call.time())).count();
            long readable = calls.stream().filter(PastCalls.PastCall::readable).count();
            RingLog.Found rings = new RingLog(this).with(number);
            People.Person person = entry(people, number);
            runOnUiThread(() -> {
                if (mine != search) return;
                show(known.isEmpty() && meant.size() > 1 ? typed : number, person, calls.size(), recordings, rings.entries().size(), rings.isWhole());
                if (readable > 0) label(found, getString(R.string.requests_readable, readable));
                if (people == null) label(found, getString(R.string.requests_entry_unreadable));
            });
        }, "find").start();
    }

    /** Null when they cannot be read. */
    private List<People.Person> people() {
        try {
            return new People(this).all();
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** What the user has written down about somebody is about that person as well, so they can ask for it. Null when there is nothing. */
    static People.Person entry(List<People.Person> people, String who) {
        return people == null ? null : people.stream().filter(one -> one.has(who)).findFirst().orElse(null);
    }

    /** @param number or, for calls of other apps, exactly what the list of calls shows */
    static List<PastCalls.PastCall> callsWith(PastCalls store, String number) {
        return store.all().stream().filter(call -> OtherApp.isCaller(number) ? call.number().isEmpty() && call.who().equals(number)
                : People.isSame(call.number(), number)).collect(Collectors.toList());
    }

    /** Everything that can be done from here is bound to this number, whatever is typed in later. */
    private void show(String number, People.Person person, int calls, long recordings, int rings, boolean isWhole) {
        String who = Look.phoneNumber(number);
        boolean isNothing = calls == 0 && rings == 0;
        if ((calls > 0 || person != null) && OtherApp.isCaller(number)) label(found, getString(R.string.requests_same_name));
        // "Nothing" is only said when that is certain.
        if (!isNothing) label(found, getString(R.string.requests_found, who, calls, recordings, rings));
        else if (isWhole) label(found, getString(R.string.requests_none, who));
        if (!isWhole) label(found, getString(R.string.requests_incomplete, who));
        if (isNothing && person == null) return;
        if (person != null) {
            found.addView(Conversations.card(this, getString(R.string.person_title), CallExport.about(this, person)));
            String others = Stream.concat(person.numbers().stream(), person.callers().stream()).filter(one -> !People.isSame(one, number) && !one.equals(number))
                    .map(Look::phoneNumber).collect(Collectors.joining("、"));
            if (!others.isEmpty()) label(found, getString(R.string.requests_others, others));
        }
        Button export = new Button(this, null, 0, R.style.Pill_Small);
        export.setText(R.string.requests_export);
        export.setOnClickListener(ignored -> confirm(
                getString(R.string.requests_export_note, who) + (person == null ? "" : getString(R.string.requests_export_entry)), R.string.requests_export, () -> chooseFile(new Agreed(number, person))));
        found.addView(export, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        quietButton(found, R.string.requests_delete, () -> {
            if (isNothing) askAboutEntry(person, "");
            else confirm(getString(R.string.requests_delete_question, who) + (person == null ? "" : getString(R.string.requests_entry_next)), R.string.delete, () -> delete(number, person));
        });
    }

    /** By itself, because the user may still need what they have written down.
     *  @param before what has just been done, to be said first */
    private void askAboutEntry(People.Person person, String before) {
        confirm(before + getString(R.string.requests_entry_question, person.name()), R.string.delete, () -> new Thread(() -> {
            int message = R.string.requests_entry_deleted;
            try {
                new People(this).delete(person.id());
            } catch (IOException error) {
                message = R.string.requests_entry_left;
            }
            int told = message;
            runOnUiThread(() -> {
                forget();
                if (!isFinishing()) tell(getString(told));
            });
        }, "delete").start());
    }

    private void chooseFile(Agreed agreed) {
        exporting = agreed;
        try {
            // The name of the file does not hold the number.
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                    .putExtra(Intent.EXTRA_TITLE, "calls.zip"), CHOOSE_FILE);
        } catch (ActivityNotFoundException none) {
            exporting = null;
            tell(getString(R.string.requests_not_exported));
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request != CHOOSE_FILE) return;
        Agreed agreed = exporting;
        exporting = null;
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri target = data.getData();
        new Thread(() -> {
            int message = export(agreed, target);
            runOnUiThread(() -> {
                if (!isFinishing()) tell(getString(message));
            });
        }, "export").start();
    }

    /** Whether the entry is still the one that the user has seen and agreed to. They may not have seen any, because it could not be read.
     *  @param now null when they cannot be read */
    static boolean isAsShown(People.Person shown, List<People.Person> now, String number) {
        return Objects.equals(shown, entry(now, number));
    }

    /** A copy that has failed must not stay behind: it is not encrypted. */
    private int export(Agreed agreed, Uri target) {
        try {
            List<People.Person> people = people();
            if (agreed == null || !isAsShown(agreed.person(), people, agreed.number())) return remove(target) ? R.string.requests_changed : R.string.requests_rest_left;
            String number = agreed.number();
            RingLog.Found rings = new RingLog(this).with(number);
            try (OutputStream output = getContentResolver().openOutputStream(target, "wt")) {
                CallExport.write(this, agreed.person(), callsWith(new PastCalls(this), number), rings.entries(), output);
            }
            return rings.isWhole() && people != null ? R.string.requests_exported : R.string.requests_partly_exported;
        } catch (IOException | RuntimeException error) {
            return remove(target) ? R.string.requests_not_exported : R.string.requests_rest_left;
        }
    }

    private boolean remove(Uri target) {
        try {
            if (DocumentsContract.deleteDocument(getContentResolver(), target)) return true;
        } catch (IOException | RuntimeException refused) {
            // Not every place allows that. Then at least nothing stays in it.
        }
        try (OutputStream empty = getContentResolver().openOutputStream(target, "wt")) {
            return empty != null;
        } catch (IOException | RuntimeException refused) {
            return false;
        }
    }

    /** @param person the entry that the user is asked about afterwards, or null */
    private void delete(String number, People.Person person) {
        new Thread(() -> {
            PastCalls store = new PastCalls(this);
            for (PastCalls.PastCall call : callsWith(store, number)) store.delete(call.time());
            int message = R.string.requests_deleted;
            try {
                new RingLog(this).delete(number);
            } catch (IOException error) {
                message = R.string.requests_partly_deleted;
            }
            int told = message;
            runOnUiThread(() -> {
                forget();
                if (isFinishing()) return;
                if (person == null) tell(getString(told));
                else askAboutEntry(person, getString(told) + "\n\n");
            });
        }, "delete").start();
    }
}
