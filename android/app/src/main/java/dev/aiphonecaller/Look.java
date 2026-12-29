package dev.aiphonecaller;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.provider.Settings;
import android.telephony.PhoneNumberUtils;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ImageSpan;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.IOException;
import java.util.Locale;

/** Small things that all screens share. */
final class Look {
    private static final String SHIZUKU = "moe.shizuku.privileged.api";

    private Look() {}

    /** Keeps the content clear of the system bars, the camera and the keyboard. */
    static void fitScreen(View root) {
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets edge = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            return insets;
        });
    }

    /** A dialog has a window of its own, so the protection of the screen below it does not cover it. */
    static void show(AlertDialog.Builder builder) {
        AlertDialog dialog = builder.create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    /** Puts an icon right before the text, both centered together. The text alone is read out. */
    static void withIcon(TextView view, int icon) {
        Drawable drawable = view.getContext().getDrawable(icon);
        int size = Math.round(view.getTextSize() * 1.25f);
        drawable.setBounds(0, 0, size, size);
        SpannableStringBuilder text = new SpannableStringBuilder(" \u2002").append(view.getText());
        text.setSpan(new ImageSpan(drawable, ImageSpan.ALIGN_CENTER), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        view.setContentDescription(view.getText());
        view.setText(text);
    }

    /** With the usual gaps, if it is a phone number. */
    static String phoneNumber(String text) {
        if (OtherApp.isCaller(text)) return text; // a name in an app may look like a number, and would lose the app
        String spaced = PhoneNumberUtils.formatNumber(text, "TW");
        return spaced == null ? text : spaced;
    }

    /** The name that the user has given to this number, or the number itself. */
    static String nameOf(Context context, String number) {
        try {
            People.Person person = new People(context).find(number);
            return person == null ? number : person.name();
        } catch (IOException unreadable) {
            return number;
        }
    }

    /** Opens Shizuku, or the page of the system about it. */
    static Intent shizuku(Context context) {
        Intent open = context.getPackageManager().getLaunchIntentForPackage(SHIZUKU);
        return open != null ? open : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", SHIZUKU, null));
    }

    static String duration(long ms) {
        return String.format(Locale.ROOT, "%d:%02d", ms / 60_000, ms / 1000 % 60);
    }

    static String price(Context context, double dollars) {
        if (dollars < 0.01) return context.getString(R.string.cost_tiny);
        return context.getString(R.string.cost, String.format(Locale.ROOT, "%.2f", dollars));
    }

    static void visible(View view, boolean visible) {
        view.setVisibility(visible ? View.VISIBLE : View.GONE);
    }
}
