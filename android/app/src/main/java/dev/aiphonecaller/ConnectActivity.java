package dev.aiphonecaller;

import android.app.KeyguardManager;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;

import dev.aiphonecaller.core.AssistantDesk;

/**
 * Connects an assistant: the user types the code that the page of the assistant shows, and approves with the fingerprint.
 * As long as this screen is open, and for ten minutes at most, that page shows a code at all.
 */
public final class ConnectActivity extends Page {
    private EditText code;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.connect_assistant));
        code = form(content);
        code.setFilters(new InputFilter[] {new InputFilter.LengthFilter(7)}); // six digits, maybe with the gap in between
        mainButton(R.string.approve, this::enter);
        if (savedInstanceState == null) Assistants.get(this).openWindow();
    }

    static EditText form(LinearLayout parent) {
        label(parent, parent.getContext().getString(R.string.connect_steps));
        return field(parent, R.id.connect_code, R.string.connect_code, R.string.connect_code_text, R.string.connect_code_hint, InputType.TYPE_CLASS_PHONE, "");
    }

    /** Stays open while the user looks at the page of the assistant, which may be on this phone. */
    @Override
    protected void onDestroy() {
        if (isFinishing()) Assistants.get(this).closeWindow();
        super.onDestroy();
    }

    private void enter() {
        if (!getSystemService(KeyguardManager.class).isDeviceSecure()) {
            tell(getString(R.string.needs_screen_lock));
            return;
        }
        AssistantDesk.Entry found = Assistants.get(this).enterCode(code.getText().toString());
        switch (found.problem()) {
            case "" -> approve(found);
            case "wrong" -> tell(getString(R.string.code_wrong));
            default -> {
                Assistants.get(this).openWindow();
                code.getText().clear();
                tell(getString(found.problem().equals("closed") ? R.string.code_too_late : R.string.code_too_many));
            }
        }
    }

    private void approve(AssistantDesk.Entry found) {
        withFingerprint(getString(R.string.approve_title, found.name()), found.host(), getString(R.string.approve_text), () -> {
            boolean done = Assistants.get(this).decide(found.signIn(), true);
            code.getText().clear();
            if (isFinishing() || isDestroyed()) return;
            tell(getString(done ? R.string.approved : R.string.code_too_late, found.name()));
        });
    }
}
