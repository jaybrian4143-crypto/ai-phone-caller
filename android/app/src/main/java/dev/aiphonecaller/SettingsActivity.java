package dev.aiphonecaller;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.EnumSet;
import java.util.Set;

/** What has to be set up once: the AI service and its key, the check without a call, and the phone permission. */
public final class SettingsActivity extends Activity {
    /** The words of the AI are being spoken in another voice. */
    private boolean isBusy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        View root = getLayoutInflater().inflate(R.layout.settings, null);
        Look.fitScreen(root);
        setContentView(root);
        findViewById(R.id.back).setOnClickListener(ignored -> finish());
        findViewById(R.id.set_key).setOnClickListener(ignored -> askForKey(AiService.chosen(this)));
        findViewById(R.id.delete_key).setOnClickListener(ignored -> confirmDeleteKey());
        findViewById(R.id.check).setOnClickListener(ignored -> check());
        findViewById(R.id.permission).setOnClickListener(ignored ->
                requestPermissions(new String[] {Manifest.permission.ANSWER_PHONE_CALLS}, 0));
        Switch keep = findViewById(R.id.keep);
        keep.setChecked(Preferences.keepCalls(this));
        keep.setOnCheckedChangeListener((ignored, on) -> {
            Preferences.keepCalls(this, on);
            if (!on) offerToDeleteCalls();
        });
        findViewById(R.id.setup).setOnClickListener(ignored -> startActivity(new Intent(this, Preferences.debugsOnDemand(this) ? DebuggingActivity.class : SetupActivity.class)));
        TextView version = findViewById(R.id.version);
        version.setText(getString(R.string.version, BuildConfig.VERSION_NAME));
    }

    @Override
    protected void onResume() {
        super.onResume();
        update();
    }

    private void update() {
        Set<AiService> withKey = EnumSet.noneOf(AiService.class);
        for (AiService service : AiService.values()) if (service.vault(this).hasKey()) withKey.add(service);
        View root = findViewById(android.R.id.content);
        RadioGroup services = root.findViewById(R.id.services);
        services.setOnCheckedChangeListener(null);
        show(root, AiService.chosen(this), withKey, isBusy,
                checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED);
        services.setOnCheckedChangeListener((group, id) -> choose(AiService.values()[group.indexOfChild(group.findViewById(id))]));
    }

    static void show(View root, AiService chosen, Set<AiService> withKey, boolean isBusy, boolean mayHangUp) {
        Context context = root.getContext();
        root.<TextView>findViewById(R.id.key_state).setText(isBusy ? R.string.preparing_words : R.string.service_text);
        RadioGroup services = root.findViewById(R.id.services);
        services.removeAllViews();
        for (AiService service : AiService.values()) {
            RadioButton button = new RadioButton(context);
            button.setId(View.generateViewId());
            button.setText(context.getString(R.string.choice, service.title, context.getString(withKey.contains(service) ? R.string.key_saved : R.string.key_missing)));
            button.setTextAppearance(R.style.Body);
            button.setButtonTintList(context.getColorStateList(R.color.switch_track));
            button.setPadding(Math.round(6 * context.getResources().getDisplayMetrics().density), 0, 0, 0);
            button.setMinHeight(Math.round(48 * context.getResources().getDisplayMetrics().density));
            button.setEnabled(!isBusy);
            services.addView(button);
            button.setChecked(service == chosen);
        }
        boolean hasKey = withKey.contains(chosen);
        root.<TextView>findViewById(R.id.set_key).setText(context.getString(hasKey ? R.string.change_key : R.string.set_key, chosen.title));
        root.findViewById(R.id.set_key).setEnabled(!isBusy);
        Look.visible(root.findViewById(R.id.delete_key), hasKey && !isBusy);
        root.<TextView>findViewById(R.id.permission_state).setText(mayHangUp ? R.string.permission_granted : R.string.permission_missing);
        Look.visible(root.findViewById(R.id.permission), !mayHangUp);
    }

    private void offerToDeleteCalls() {
        PastCalls calls = new PastCalls(this);
        if (calls.all().isEmpty()) return;
        Look.show(new AlertDialog.Builder(this).setMessage(R.string.keep_off_question)
                .setNegativeButton(R.string.keep_old, null)
                .setPositiveButton(R.string.delete, (dialog, which) -> calls.deleteAll()));
    }

    /** The call screen of the main activity shows how it goes. */
    private void check() {
        if (isBusy) return;
        if (!AiService.chosen(this).vault(this).hasKey()) tell(R.string.key_needed_text);
        else if (!HelperLink.state(this).isReady()) tell(Preferences.debugsOnDemand(this) ? R.string.port_closed_text : R.string.check_needs_helper);
        else if (!CallService.start(this, null, getString(R.string.dry_run_task))) tell(R.string.start_refused);
        else finish();
    }

    /** @param wanted the service that the key is for. It is used from then on. */
    private void askForKey(AiService wanted) {
        EditText input = new EditText(this);
        input.setHint(getString(R.string.key_hint, wanted.title));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        CheckBox paid = new CheckBox(this);
        paid.setText(R.string.key_paid);
        paid.setVisibility(wanted == AiService.GOOGLE ? View.VISIBLE : View.GONE);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int margin = Math.round(20 * getResources().getDisplayMetrics().density);
        form.setPadding(margin, 0, margin, 0);
        form.addView(input);
        form.addView(paid);
        String explanation = getString(R.string.key_explanation, wanted.title);
        Look.show(new AlertDialog.Builder(this).setTitle(getString(R.string.key_title, wanted.title))
                .setMessage(wanted == AiService.GOOGLE ? getString(R.string.key_google) + "\n\n" + explanation : explanation).setView(form)
                .setOnDismissListener(ignored -> update()) // the choice goes back when there is no key
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, (ignored, which) -> {
                    String key = input.getText().toString().strip();
                    input.getText().clear();
                    if (key.isEmpty()) return;
                    if (wanted == AiService.GOOGLE && !paid.isChecked()) {
                        tell(getString(R.string.key_needs_billing));
                        return;
                    }
                    try {
                        wanted.vault(this).save(key);
                        use(wanted);
                    } catch (GeneralSecurityException error) {
                        tell(getString(R.string.key_not_saved));
                    }
                }));
    }

    private void choose(AiService wanted) {
        if (wanted == AiService.chosen(this)) return;
        if (wanted.vault(this).hasKey()) use(wanted);
        else askForKey(wanted);
    }

    /** While the AI answers calls, its words have to be there in the new voice first. Until then everything stays as it is. */
    private void use(AiService wanted) {
        isBusy = true;
        update();
        new Thread(() -> {
            String problem = null;
            try {
                Answering answering = Answering.load(this);
                if (answering.isLive()) Recitals.prepare(this, wanted, wanted.vault(this).load(), answering.words(this));
                Preferences.service(this, wanted);
            } catch (IOException | GeneralSecurityException error) {
                problem = CallService.explain(this, wanted, String.valueOf(error.getMessage()));
            }
            String told = problem;
            runOnUiThread(() -> {
                isBusy = false;
                if (isFinishing() || isDestroyed()) return;
                update();
                if (told != null) tell(getString(R.string.service_not_changed, told));
            });
        }, "service").start();
    }

    private void confirmDeleteKey() {
        AiService service = AiService.chosen(this);
        Look.show(new AlertDialog.Builder(this).setMessage(getString(R.string.delete_key_question, service.title))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete_key, (dialog, which) -> {
                    service.vault(this).delete();
                    update();
                }));
    }

    private void tell(int message) {
        tell(getString(message));
    }

    private void tell(String message) {
        Look.show(new AlertDialog.Builder(this).setMessage(message).setPositiveButton(R.string.ok, null));
    }
}
