package dev.aiphonecaller;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.hardware.biometrics.BiometricManager.Authenticators;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** The frame of the screens that are opened from another one: a title, cards, and maybe a button below. */
abstract class Page extends Activity {
    protected LinearLayout content;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        View root = getLayoutInflater().inflate(R.layout.page, null);
        Look.fitScreen(root);
        setContentView(root);
        content = findViewById(R.id.content);
        findViewById(R.id.back).setOnClickListener(ignored -> finish());
    }

    protected void title(CharSequence title) {
        this.<TextView>findViewById(R.id.title).setText(title);
    }

    protected void mainButton(int label, Runnable action) {
        Button button = findViewById(R.id.main);
        button.setText(label);
        button.setOnClickListener(ignored -> action.run());
        Look.visible(findViewById(R.id.bottom), true);
    }

    protected void tell(CharSequence message) {
        Look.show(new AlertDialog.Builder(this).setMessage(message).setPositiveButton(R.string.ok, null));
    }

    protected void confirm(CharSequence question, int label, Runnable action) {
        Look.show(new AlertDialog.Builder(this).setMessage(question).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(label, (dialog, which) -> action.run()));
    }

    /** Does something only after the user has shown who they are. Also when they have left this screen in the meantime. */
    protected void withFingerprint(CharSequence title, CharSequence subtitle, CharSequence text, Runnable action) {
        if (!getSystemService(KeyguardManager.class).isDeviceSecure()) {
            tell(getString(R.string.needs_screen_lock));
            return;
        }
        new BiometricPrompt.Builder(this).setTitle(title).setSubtitle(subtitle).setDescription(text)
                .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG | Authenticators.DEVICE_CREDENTIAL)
                .build()
                .authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        action.run();
                    }

                    @Override
                    public void onAuthenticationError(int error, CharSequence message) {
                        // Cancelled, or not recognized. Nothing has been allowed; the user can try again.
                    }
                });
    }

    /** A card that opens something. */
    static View row(LinearLayout parent, int icon, CharSequence heading, CharSequence text, Runnable action) {
        View row = LayoutInflater.from(parent.getContext()).inflate(R.layout.row, parent, false);
        row.<ImageView>findViewById(R.id.icon).setImageResource(icon);
        row.<TextView>findViewById(R.id.heading).setText(heading);
        TextView below = row.findViewById(R.id.text);
        below.setText(text);
        Look.visible(below, text.length() > 0);
        row.setOnClickListener(ignored -> action.run());
        parent.addView(row);
        return row;
    }

    /** A card to write in.
     *  @param id has to be the same every time, so that Android can restore what was written */
    static EditText field(LinearLayout parent, int id, int label, int explanation, int hint, int inputType, String text) {
        Context context = parent.getContext();
        return field(parent, id, context.getString(label), context.getString(explanation), hint, inputType, text);
    }

    static EditText field(LinearLayout parent, int id, String label, String explanation, int hint, int inputType, String text) {
        View card = LayoutInflater.from(parent.getContext()).inflate(R.layout.field, parent, false);
        TextView name = card.findViewById(R.id.label);
        name.setText(label);
        card.<TextView>findViewById(R.id.explanation).setText(explanation);
        EditText input = card.findViewById(R.id.input);
        input.setId(id);
        name.setLabelFor(id);
        if (hint != 0) input.setHint(hint);
        input.setInputType(inputType);
        input.setText(text);
        parent.addView(card);
        return input;
    }

    /** A card with a switch. */
    static Switch toggle(LinearLayout parent, int id, int heading, int text, boolean on) {
        Context context = parent.getContext();
        return toggle(parent, id, context.getString(heading), context.getString(text), on);
    }

    static Switch toggle(LinearLayout parent, int id, String heading, String text, boolean on) {
        View card = LayoutInflater.from(parent.getContext()).inflate(R.layout.toggle, parent, false);
        TextView name = card.findViewById(R.id.heading);
        name.setText(heading);
        card.<TextView>findViewById(R.id.text).setText(text);
        Switch toggle = card.findViewById(R.id.toggle);
        toggle.setId(id);
        name.setLabelFor(id);
        toggle.setChecked(on);
        parent.addView(card);
        return toggle;
    }

    /** Plain text between the cards. */
    static TextView label(LinearLayout parent, CharSequence text) {
        TextView view = new TextView(parent.getContext(), null, 0, R.style.Label);
        view.setText(text);
        view.setTextSize(14);
        int gap = Math.round(6 * parent.getResources().getDisplayMetrics().density);
        view.setPadding(gap, gap, gap, gap);
        parent.addView(view);
        return view;
    }

    /** A button that removes something, less prominent than the others. */
    static void quietButton(LinearLayout parent, int label, Runnable action) {
        Button button = new Button(parent.getContext(), null, 0, R.style.Pill_Small);
        button.setText(label);
        button.setTextColor(parent.getContext().getColor(R.color.danger));
        button.setBackgroundResource(R.drawable.round_press);
        button.setOnClickListener(ignored -> action.run());
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        place.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        parent.addView(button, place);
    }
}
