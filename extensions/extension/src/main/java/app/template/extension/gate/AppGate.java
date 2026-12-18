package app.template.extension.gate;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public final class AppGate {
    private static final String PREF_NAME = "morphe_custom_gate";
    private static final String KEY_UNLOCKED_HASH = "unlocked_hash";

    private static volatile String expectedHash = "";
    private static AlertDialog activeDialog = null;

    public static void install(Application app, String targetHash) {
        if (app == null || targetHash == null || targetHash.isEmpty()) {
            return;
        }
        expectedHash = targetHash;
        if (isUnlocked(app)) {
            return;
        }

        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(final Activity activity) {
                if (isUnlocked(activity)) {
                    return;
                }
                if (activeDialog != null && activeDialog.isShowing()) {
                    return;
                }
                if (activity.getWindow() != null) {
                    activity.getWindow().getDecorView().post(new Runnable() {
                        @Override
                        public void run() {
                            showGateDialog(activity);
                        }
                    });
                }
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                if (activeDialog != null && activeDialog.isShowing()) {
                    try {
                        activeDialog.dismiss();
                    } catch (Throwable ignored) {
                    }
                    activeDialog = null;
                }
            }

            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivityStarted(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
        });
    }

    private static boolean isUnlocked(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String savedHash = prefs.getString(KEY_UNLOCKED_HASH, "");
        return !expectedHash.isEmpty() && expectedHash.equalsIgnoreCase(savedHash);
    }

    private static void showGateDialog(final Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (isUnlocked(activity) || (activeDialog != null && activeDialog.isShowing())) {
            return;
        }

        final EditText input = new EditText(activity);
        input.setHint("Enter password");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        container.setPadding(pad, pad / 2, pad, 0);
        container.addView(input);

        AlertDialog.Builder builder = new AlertDialog.Builder(
                activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        builder.setTitle("Activation Required");
        builder.setMessage("Enter your password to unlock this app.");
        builder.setView(container);
        builder.setCancelable(false);
        builder.setPositiveButton("Unlock", null);
        builder.setNegativeButton("Exit", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface d, int which) {
                activeDialog = null;
                activity.finishAffinity();
                System.exit(0);
            }
        });

        final AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialog = null;
            }
        });

        try {
            activeDialog = dialog;
            dialog.show();
            Button unlockBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (unlockBtn != null) {
                unlockBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        String entered = input.getText().toString();
                        if (expectedHash.equalsIgnoreCase(sha256(entered))) {
                            activity.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                                    .edit()
                                    .putString(KEY_UNLOCKED_HASH, expectedHash)
                                    .apply();
                            dialog.dismiss();
                        } else {
                            input.setError("Incorrect password");
                            input.setText("");
                        }
                    }
                });
            }
        } catch (Throwable t) {
            activeDialog = null;
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xff;
                out[i * 2] = hex[v >>> 4];
                out[i * 2 + 1] = hex[v & 0x0f];
            }
            return new String(out);
        } catch (Exception e) {
            return "";
        }
    }
}
