package dev.aiphonecaller;

import android.content.Intent;
import android.os.Bundle;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** All people that the user has told the AI something about. */
public final class PeopleActivity extends Page {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.people));
        mainButton(R.string.add_person, () -> startActivity(new Intent(this, PersonActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        content.removeAllViews();
        try {
            List<People.Person> people = new People(this).all();
            if (people.isEmpty()) label(content, getString(R.string.people_empty));
            for (People.Person person : people) {
                String numbers = Stream.concat(person.numbers().stream().map(Look::phoneNumber), person.callers().stream()).collect(Collectors.joining("、"));
                row(content, R.drawable.ic_person, person.name(), numbers,
                        () -> startActivity(new Intent(this, PersonActivity.class).putExtra(PersonActivity.ID, person.id())));
            }
        } catch (IOException unreadable) {
            label(content, getString(R.string.not_loaded));
        }
    }
}
