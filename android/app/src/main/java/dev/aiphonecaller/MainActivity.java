package dev.aiphonecaller;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.database.Cursor;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;

import java.io.IOException;
import java.util.List;

/** Shows the home screen, or the call as long as there is one to look at. */
public final class MainActivity extends Activity implements HomeScreen.Actions {
    private static final long REFRESH_MS = 400;
    private static final long REFRESH_WHILE_TALKING_MS = 90;
    private static final int PICK_CONTACT = 1;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private HomeScreen home;
    private CallScreen call;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            LiveCall.Stage stage = update();
            handler.postDelayed(this, stage == LiveCall.Stage.TALKING ? REFRESH_WHILE_TALKING_MS : REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Keeps the number, the task and the conversation out of screenshots and recent apps.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        showOverLock(LiveCall.snapshot());
        home = new HomeScreen(this, this);
        call = new CallScreen(this, new CallScreen.Actions() {
            @Override
            public void hangUp() {
                CallService.hangUp(MainActivity.this);
            }

            @Override
            public void takeOver() {
                CallService.takeOver();
            }

            @Override
            public void refuse() {
                CallService.refuse();
            }

            @Override
            public void leave() {
                leaveCall();
            }
        });
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundResource(R.color.background);
        root.addView(home.view);
        root.addView(call.view);
        Look.fitScreen(root);
        setContentView(root);
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> {
            if (LiveCall.snapshot().stage() == LiveCall.Stage.ENDED) leaveCall();
            else moveTaskToBack(true); // a running call goes on
        });
        // The first shows the hang-up button during a call, the second hangs up when the helper is gone.
        requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ANSWER_PHONE_CALLS}, 0);
    }

    @Override
    protected void onStart() {
        super.onStart();
        HelperLink.start(this);
        handler.post(refresh);
        PurgeJob.schedule(this);
        ReadyJob.clear(this);
        load();
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(refresh);
        super.onStop();
    }

    private LiveCall.Stage update() {
        LiveCall.Snapshot now = LiveCall.snapshot();
        showOverLock(now);
        boolean inCall = now.stage() != LiveCall.Stage.NONE;
        Look.visible(home.view, !inCall);
        Look.visible(call.view, inCall);
        if (inCall) call.show(now, getSystemService(KeyguardManager.class).isKeyguardLocked());
        else home.show(HelperLink.state(this), AiService.chosen(this).vault(this).hasKey(), Preferences.debugsOnDemand(this) || SetupActivity.staysWithoutWifi(this));
        return now.stage();
    }

    /** While somebody waits for the user, the call can be taken without unlocking the phone. Nothing else can. */
    private void showOverLock(LiveCall.Snapshot now) {
        setShowWhenLocked(now.urgent() != null);
        setTurnScreenOn(now.urgent() != null);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        showOverLock(LiveCall.snapshot());
    }

    private void leaveCall() {
        LiveCall.dismiss();
        update();
        load();
    }

    /** Reading and decrypting takes a moment, so the home screen gets its lists a little later. */
    private void load() {
        new Thread(() -> {
            List<People.Person> people = List.of();
            List<Tasks.Task> tasks = List.of();
            try {
                people = new People(this).all();
                tasks = new Tasks(this).all();
            } catch (IOException unreadable) {
                runOnUiThread(() -> tell(R.string.not_loaded));
            }
            List<People.Person> known = people;
            List<Tasks.Task> saved = tasks;
            List<PastCalls.PastCall> calls = new PastCalls(this).all();
            Answering.giveBackControl(this);
            new Thread(() -> Recitals.prepareAgain(this), "words").start();
            runOnUiThread(() -> home.show(known, saved, calls));
        }, "load").start();
    }

    private void tell(int message) {
        if (!isFinishing()) Look.show(new AlertDialog.Builder(this).setMessage(message).setPositiveButton(R.string.ok, null));
    }

    @Override
    public void pickContact() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_PICK).setType(Phone.CONTENT_TYPE), PICK_CONTACT);
        } catch (ActivityNotFoundException none) {
            tell(R.string.no_contacts);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request != PICK_CONTACT || result != RESULT_OK || data == null || data.getData() == null) return;
        // The permission to read this one entry ends soon, so the number is taken at once.
        try (Cursor contact = getContentResolver().query(data.getData(), new String[] {Phone.NUMBER}, null, null, null)) {
            if (contact != null && contact.moveToFirst()) home.setNumber(contact.getString(0));
        } catch (SecurityException refused) {
            tell(R.string.no_contacts);
        }
    }

    @Override
    public void editPerson(People.Person person, String number) {
        Intent edit = new Intent(this, PersonActivity.class);
        if (person != null) edit.putExtra(PersonActivity.ID, person.id());
        else PersonActivity.prepareNew(number);
        startActivity(edit);
    }

    @Override
    public void openPeople() {
        startActivity(new Intent(this, PeopleActivity.class));
    }

    @Override
    public void openAnswering() {
        startActivity(new Intent(this, AnsweringActivity.class));
    }

    @Override
    public void openAssistants() {
        startActivity(new Intent(this, AssistantsActivity.class));
    }

    @Override
    public void openCalls() {
        startActivity(new Intent(this, PastCallsActivity.class));
    }

    @Override
    public void saveTask(String text) {
        EditText title = new EditText(this);
        title.setHint(R.string.save_task_hint);
        title.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        FrameLayout frame = new FrameLayout(this);
        int margin = Math.round(20 * getResources().getDisplayMetrics().density);
        frame.setPadding(margin, 0, margin, 0);
        frame.addView(title);
        Look.show(new AlertDialog.Builder(this).setTitle(R.string.save_task_title).setView(frame).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, (dialog, which) -> {
                    String name = title.getText().toString().strip();
                    if (!name.isEmpty()) store(() -> new Tasks(this).save(new Tasks.Task(name, text)));
                }));
    }

    @Override
    public void deleteTask(Tasks.Task task) {
        Look.show(new AlertDialog.Builder(this).setMessage(getString(R.string.delete_task_question, task.title())).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete, (dialog, which) -> store(() -> new Tasks(this).delete(task.title()))));
    }

    private interface Change {
        void make() throws IOException;
    }

    private void store(Change change) {
        try {
            change.make();
        } catch (IOException error) {
            tell(R.string.not_stored);
        }
        load();
    }

    @Override
    public void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    @Override
    public void openShizuku() {
        startActivity(Look.shizuku(this));
    }

    @Override
    public void openSetup() {
        startActivity(new Intent(this, Preferences.debugsOnDemand(this) ? DebuggingActivity.class : SetupActivity.class));
    }

    @Override
    public void reconnect() {
        HelperLink.start(this);
    }

    @Override
    public void callIn(OtherApp app, People.Person person, String task) {
        if (!CallService.startIn(this, app, person, task)) tell(R.string.start_refused);
        View focus = getCurrentFocus();
        if (focus != null) focus.clearFocus();
    }

    private String describe(String number) {
        String name = Look.nameOf(this, number);
        String spaced = Look.phoneNumber(number);
        return name.equals(number) ? spaced : name + "\n" + spaced;
    }

    @Override
    public void call(String number, String task) {
        Look.show(new AlertDialog.Builder(this).setTitle(R.string.confirm_title)
                .setMessage(getString(R.string.confirm_text, describe(number), task, AiService.chosen(this).title))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.call, (dialog, which) -> {
                    if (!CallService.start(this, number, task)) tell(R.string.start_refused);
                    View focus = getCurrentFocus();
                    if (focus != null) focus.clearFocus();
                }));
    }
}
