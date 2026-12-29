package dev.aiphonecaller.helper;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Process;

/**
 * The audio service checks that a caller's package belongs to its user id. The helper process runs
 * as the shell user, so it has to name the shell package instead of this app.
 */
final class ShellContext extends ContextWrapper {
    private static final String SHELL_PACKAGE = "com.android.shell";

    ShellContext(Context base) {
        super(base);
    }

    @Override
    public String getPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public String getOpPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public AttributionSource getAttributionSource() {
        return new AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build();
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }
}
