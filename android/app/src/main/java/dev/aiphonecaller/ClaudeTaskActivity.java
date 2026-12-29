package dev.aiphonecaller;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;

import java.io.IOException;

/** Which scheduled task of Claude is started for a call, and when. The user makes it in Claude and copies address and token. */
public final class ClaudeTaskActivity extends Page {
    private EditText address;
    private EditText token;
    private Switch afterwards;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title(getString(R.string.claude_task));
        ClaudeTask now = ClaudeTask.load(this);
        form(content, now);
        address = findViewById(R.id.claude_address);
        token = findViewById(R.id.claude_token);
        afterwards = findViewById(R.id.claude_afterwards);
        address.setSaveEnabled(false);
        token.setSaveEnabled(false); // Android would keep what is typed outside of our encrypted files
        quietButton(content, R.string.claude_copy, () -> getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText(getString(R.string.claude_task), getString(R.string.claude_prompt, getString(R.string.supervise_prompt), getString(R.string.remind_prompt)))));
        if (now != null) {
            quietButton(content, R.string.claude_try, this::tryIt);
            quietButton(content, R.string.delete, () -> {
                ClaudeTask.delete(this);
                finish();
            });
        }
        mainButton(R.string.save, this::save);
    }

    static void form(LinearLayout parent, ClaudeTask now) {
        label(parent, parent.getContext().getString(R.string.claude_steps));
        field(parent, R.id.claude_address, R.string.claude_address, R.string.claude_address_text, 0, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                now == null ? "" : now.address());
        field(parent, R.id.claude_token, R.string.claude_token, now == null ? R.string.claude_token_text : R.string.claude_token_kept, 0,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, "");
        toggle(parent, R.id.claude_afterwards, R.string.claude_afterwards, R.string.claude_afterwards_text, now != null && now.afterwards());
    }

    private void save() {
        ClaudeTask before = ClaudeTask.load(this);
        String typed = token.getText().toString().strip();
        ClaudeTask wanted = new ClaudeTask(address.getText().toString().strip(), typed.isEmpty() && before != null ? before.token() : typed, afterwards.isChecked());
        if (!wanted.isValid()) {
            tell(getString(R.string.claude_invalid));
            return;
        }
        try {
            wanted.save(this);
        } catch (IOException error) {
            tell(getString(R.string.not_stored));
            return;
        }
        finish();
    }

    private void tryIt() {
        ClaudeTask task = ClaudeTask.load(this);
        if (task == null) return;
        new Thread(() -> {
            int status = task.start("test");
            runOnUiThread(() -> {
                if (!isFinishing()) tell(status >= 200 && status < 300 ? getString(R.string.claude_started) : getString(R.string.claude_not_started, status));
            });
        }, "try-claude").start();
    }
}
