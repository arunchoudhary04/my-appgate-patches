package app.template.extension.gate;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONObject;

public final class AppGate {
    private static final String PREF_NAME = "morphe_remote_gate";
    private static final String KEY_UUID = "device_uuid";
    private static final String KEY_UNLOCKED = "is_unlocked";
    private static final String KEY_LAST_VERIFIED_MS = "last_verified_ms";
    private static final String KEY_GRACE_HOURS = "grace_hours";

    private static final int DEFAULT_GRACE_HOURS = 24;
    private static final long CHECK_COOLDOWN_MS = 5 * 60 * 1000L;
    private static final long MAX_BACKWARD_CLOCK_SKEW_MS = 60 * 60 * 1000L;

    private static final int DIALOG_NONE = 0;
    private static final int DIALOG_PASSWORD = 1;
    private static final int DIALOG_OFFLINE = 2;
    private static final int DIALOG_REVOKED = 3;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static volatile WeakReference<Activity> currentActivityRef = new WeakReference<>(null);
    private static volatile WeakReference<Activity> dialogOwnerRef = new WeakReference<>(null);
    private static volatile boolean checkInFlight = false;
    private static volatile long lastCheckAttemptMs = 0L;
    private static volatile String revokedMessage = null;
    private static AlertDialog activeDialog = null;
    private static int activeDialogType = DIALOG_NONE;

    // Patched at build time by PasswordGatePatch.kt
    public static String getApiUrl() {
        return System.getProperty("morphe.gate.url", "");
    }

    // Patched at build time by PasswordGatePatch.kt
    public static String getApiSecret() {
        return System.getProperty("morphe.gate.secret", "");
    }

    public static void install(Application app) {
        if (app == null) {
            return;
        }
        String url = getApiUrl();
        if (url == null || url.trim().isEmpty()) {
            return;
        }
        getOrCreateUuid(app);

        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(final Activity activity) {
                currentActivityRef = new WeakReference<>(activity);
                if (activity.getWindow() == null) {
                    return;
                }
                activity.getWindow().getDecorView().post(new Runnable() {
                    @Override
                    public void run() {
                        handleActivityReady(activity);
                    }
                });
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                // Only dismiss if the destroyed activity actually owns the active dialog
                if (dialogOwnerRef.get() == activity) {
                    dismissActiveDialog();
                    final Context appCtx = activity.getApplicationContext();
                    MAIN_HANDLER.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            Activity host = currentActivityRef.get();
                            if (!isActivityDead(host) && (!isUnlocked(appCtx) || revokedMessage != null)) {
                                handleActivityReady(host);
                            }
                        }
                    }, 100L);
                }
            }

            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivityStarted(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
        });
    }

    private static void handleActivityReady(Activity activity) {
        if (isActivityDead(activity)) {
            return;
        }
        if (revokedMessage != null) {
            showRevokedDialog(activity, revokedMessage);
            return;
        }
        if (!isUnlocked(activity)) {
            showPasswordDialog(activity, "Enter your password to activate this device.");
            return;
        }
        if (!isWithinOfflineGrace(activity)) {
            showOfflineExpiredDialog(activity, "Offline grace period expired. Connect to the internet to verify access.");
            runBackgroundCheck(activity, true);
            return;
        }
        runBackgroundCheck(activity, false);
    }

    private static void runBackgroundCheck(final Activity activity, boolean force) {
        long now = System.currentTimeMillis();
        if (checkInFlight) {
            return;
        }
        if (!force && lastCheckAttemptMs > 0L && (now - lastCheckAttemptMs) < CHECK_COOLDOWN_MS) {
            return;
        }
        checkInFlight = true;
        lastCheckAttemptMs = now;

        final Context appCtx = activity.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final ServerResponse resp = sendRequest(appCtx, "check", null);
                checkInFlight = false;

                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        Activity host = currentActivityRef.get();
                        if (resp.networkError) {
                            if (!isWithinOfflineGrace(appCtx) && !isActivityDead(host)) {
                                showOfflineExpiredDialog(
                                        host,
                                        "Unable to verify access online (" + resp.message + "). Connect to the internet and tap Retry.");
                            }
                            return;
                        }

                        if (resp.graceHours > 0) {
                            saveGraceHours(appCtx, resp.graceHours);
                        }

                        if (resp.isUnlocked()) {
                            revokedMessage = null;
                            markUnlocked(appCtx);
                            dismissActiveDialog();
                        } else if (resp.isRevoked()) {
                            String msg = resp.message.isEmpty()
                                    ? "Access to this app has been revoked remotely."
                                    : resp.message;
                            revokedMessage = msg;
                            clearUnlocked(appCtx);
                            if (!isActivityDead(host)) {
                                showRevokedDialog(host, msg);
                            }
                        } else {
                            revokedMessage = null;
                            clearUnlocked(appCtx);
                            if (!isActivityDead(host)) {
                                String msg = resp.message.isEmpty()
                                        ? "This device was locked remotely. Enter your password to unlock."
                                        : resp.message;
                                showPasswordDialog(host, msg);
                            }
                        }
                    }
                });
            }
        }, "AppGate-Check").start();
    }

    private static void showPasswordDialog(final Activity activity, final String message) {
        if (isActivityDead(activity)) {
            return;
        }
        if (isDialogShowingFor(activity, DIALOG_PASSWORD)) {
            return;
        }
        dismissActiveDialog();

        final EditText input = new EditText(activity);
        input.setHint("Enter password");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        TextView uuidLabel = new TextView(activity);
        uuidLabel.setText("Device ID: " + getOrCreateUuid(activity));
        uuidLabel.setTextSize(11f);
        uuidLabel.setAlpha(0.65f);

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        container.setPadding(pad, pad / 2, pad, 0);
        container.addView(input);
        uuidLabel.setPadding(0, pad / 2, 0, 0);
        container.addView(uuidLabel);

        AlertDialog.Builder builder = new AlertDialog.Builder(
                activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        builder.setTitle("Activation Required");
        builder.setMessage(message);
        builder.setView(container);
        builder.setCancelable(false);
        builder.setPositiveButton("Unlock", null);
        builder.setNegativeButton("Exit", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface d, int which) {
                exitApp(activity);
            }
        });

        final AlertDialog dialog = builder.create();
        attachGuardDismissListener(dialog, activity.getApplicationContext());

        try {
            activeDialog = dialog;
            activeDialogType = DIALOG_PASSWORD;
            dialogOwnerRef = new WeakReference<>(activity);
            dialog.show();

            final Button unlockBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (unlockBtn != null) {
                unlockBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        final String entered = input.getText().toString();
                        if (entered.trim().isEmpty()) {
                            input.setError("Enter a password");
                            return;
                        }
                        unlockBtn.setEnabled(false);
                        unlockBtn.setText("Verifying...");
                        input.setError(null);

                        final Context appCtx = activity.getApplicationContext();
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                final ServerResponse resp = sendRequest(appCtx, "unlock", entered);
                                MAIN_HANDLER.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isActivityDead(activity)) {
                                            return;
                                        }
                                        if (resp.networkError) {
                                            unlockBtn.setEnabled(true);
                                            unlockBtn.setText("Unlock");
                                            input.setError("Network error: " + resp.message);
                                            return;
                                        }
                                        if (resp.graceHours > 0) {
                                            saveGraceHours(appCtx, resp.graceHours);
                                        }
                                        if (resp.isUnlocked()) {
                                            revokedMessage = null;
                                            markUnlocked(appCtx);
                                            lastCheckAttemptMs = System.currentTimeMillis();
                                            dismissActiveDialog();
                                        } else if (resp.isRevoked()) {
                                            String msg = resp.message.isEmpty()
                                                    ? "Access to this app has been revoked."
                                                    : resp.message;
                                            revokedMessage = msg;
                                            clearUnlocked(appCtx);
                                            showRevokedDialog(activity, msg);
                                        } else {
                                            unlockBtn.setEnabled(true);
                                            unlockBtn.setText("Unlock");
                                            input.setText("");
                                            input.setError(resp.message.isEmpty() ? "Incorrect password" : resp.message);
                                        }
                                    }
                                });
                            }
                        }, "AppGate-Unlock").start();
                    }
                });
            }
        } catch (Throwable t) {
            clearDialogRefs();
        }
    }

    private static void showOfflineExpiredDialog(final Activity activity, String message) {
        if (isActivityDead(activity)) {
            return;
        }
        if (isDialogShowingFor(activity, DIALOG_OFFLINE)) {
            return;
        }
        dismissActiveDialog();

        AlertDialog.Builder builder = new AlertDialog.Builder(
                activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        builder.setTitle("Verification Required");
        builder.setMessage(message + "\n\nDevice ID: " + getOrCreateUuid(activity));
        builder.setCancelable(false);
        builder.setPositiveButton("Retry", null);
        builder.setNegativeButton("Exit", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface d, int which) {
                exitApp(activity);
            }
        });

        final AlertDialog dialog = builder.create();
        attachGuardDismissListener(dialog, activity.getApplicationContext());

        try {
            activeDialog = dialog;
            activeDialogType = DIALOG_OFFLINE;
            dialogOwnerRef = new WeakReference<>(activity);
            dialog.show();

            final Button retryBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (retryBtn != null) {
                retryBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        retryBtn.setEnabled(false);
                        retryBtn.setText("Checking...");
                        runBackgroundCheck(activity, true);
                        MAIN_HANDLER.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (dialog.isShowing()) {
                                    retryBtn.setEnabled(true);
                                    retryBtn.setText("Retry");
                                }
                            }
                        }, 4000L);
                    }
                });
            }
        } catch (Throwable t) {
            clearDialogRefs();
        }
    }

    private static void showRevokedDialog(final Activity activity, String message) {
        if (isActivityDead(activity)) {
            return;
        }
        if (isDialogShowingFor(activity, DIALOG_REVOKED)) {
            return;
        }
        dismissActiveDialog();

        AlertDialog.Builder builder = new AlertDialog.Builder(
                activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        builder.setTitle("Access Revoked");
        builder.setMessage(message + "\n\nDevice ID: " + getOrCreateUuid(activity));
        builder.setCancelable(false);
        builder.setPositiveButton("Exit", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface d, int which) {
                exitApp(activity);
            }
        });

        final AlertDialog dialog = builder.create();
        attachGuardDismissListener(dialog, activity.getApplicationContext());

        try {
            activeDialog = dialog;
            activeDialogType = DIALOG_REVOKED;
            dialogOwnerRef = new WeakReference<>(activity);
            dialog.show();
        } catch (Throwable t) {
            clearDialogRefs();
        }
    }

    private static boolean isDialogShowingFor(Activity activity, int type) {
        return activeDialog != null
                && activeDialog.isShowing()
                && activeDialogType == type
                && dialogOwnerRef.get() == activity;
    }

    private static void attachGuardDismissListener(final AlertDialog dialog, final Context appCtx) {
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                // Only runs when dismissed externally (not via dismissActiveDialog)
                if (activeDialog == dialog) {
                    clearDialogRefs();
                    if (!isUnlocked(appCtx) || revokedMessage != null || !isWithinOfflineGrace(appCtx)) {
                        MAIN_HANDLER.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                Activity host = currentActivityRef.get();
                                if (!isActivityDead(host)) {
                                    handleActivityReady(host);
                                }
                            }
                        }, 150L);
                    }
                }
            }
        });
    }

    private static void clearDialogRefs() {
        activeDialog = null;
        activeDialogType = DIALOG_NONE;
        dialogOwnerRef = new WeakReference<>(null);
    }

    private static ServerResponse sendRequest(Context ctx, String action, String password) {
        HttpURLConnection postConn = null;
        HttpURLConnection getConn = null;
        try {
            String apiUrl = getApiUrl().trim();
            String secret = getApiSecret().trim();
            String uuid = getOrCreateUuid(ctx);
            String model = (Build.MANUFACTURER + " " + Build.MODEL).trim();
            String pkg = ctx.getPackageName();

            JSONObject payload = new JSONObject();
            payload.put("secret", secret);
            payload.put("api_key", secret);
            payload.put("action", action);
            payload.put("device_uuid", uuid);
            payload.put("device_id", uuid);
            payload.put("device_model", model);
            payload.put("model", model);
            payload.put("app_package", pkg);
            payload.put("app_name", pkg);
            if (password != null) {
                payload.put("password", password);
            }

            byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);

            postConn = (HttpURLConnection) new URL(apiUrl).openConnection();
            postConn.setRequestMethod("POST");
            postConn.setConnectTimeout(15000);
            postConn.setReadTimeout(15000);
            postConn.setInstanceFollowRedirects(false);
            postConn.setDoOutput(true);
            postConn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            postConn.setRequestProperty("Accept", "application/json");

            try (OutputStream os = postConn.getOutputStream()) {
                os.write(bodyBytes);
                os.flush();
            }

            int code = postConn.getResponseCode();
            String rawResponse;

            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String redirectUrl = postConn.getHeaderField("Location");
                postConn.disconnect();
                postConn = null;
                if (redirectUrl == null || redirectUrl.isEmpty()) {
                    return ServerResponse.error("Empty redirect from Apps Script");
                }
                getConn = (HttpURLConnection) new URL(redirectUrl).openConnection();
                getConn.setRequestMethod("GET");
                getConn.setConnectTimeout(15000);
                getConn.setReadTimeout(15000);
                getConn.setInstanceFollowRedirects(true);
                getConn.setRequestProperty("Accept", "application/json");
                int finalCode = getConn.getResponseCode();
                rawResponse = readStream(finalCode >= 400 ? getConn.getErrorStream() : getConn.getInputStream());
            } else {
                rawResponse = readStream(code >= 400 ? postConn.getErrorStream() : postConn.getInputStream());
            }

            String trimmed = rawResponse == null ? "" : rawResponse.trim();
            if (!trimmed.startsWith("{")) {
                return ServerResponse.error("Non-JSON reply; check Web App 'Anyone' access");
            }

            JSONObject json = new JSONObject(trimmed);
            String status = json.optString("status", "");
            if (status.isEmpty()) {
                status = json.optString("result", "");
            }
            String message = json.optString("message", "");
            if (message.isEmpty()) {
                message = json.optString("detail", "");
            }
            int grace = json.optInt("grace_hours", -1);
            if (grace <= 0) {
                grace = json.optInt("offline_grace_hours", -1);
            }
            return new ServerResponse(false, status.trim().toUpperCase(Locale.US), message.trim(), grace);
        } catch (Throwable t) {
            String err = t.getMessage();
            return ServerResponse.error(err == null || err.isEmpty() ? t.getClass().getSimpleName() : err);
        } finally {
            if (postConn != null) {
                postConn.disconnect();
            }
            if (getConn != null) {
                getConn.disconnect();
            }
        }
    }

    private static String readStream(InputStream is) throws Exception {
        if (is == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static String getOrCreateUuid(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String uuid = prefs.getString(KEY_UUID, "");
        if (uuid == null || uuid.isEmpty()) {
            uuid = UUID.randomUUID().toString();
            prefs.edit().putString(KEY_UUID, uuid).apply();
        }
        return uuid;
    }

    private static boolean isUnlocked(Context ctx) {
        return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_UNLOCKED, false);
    }

    private static void markUnlocked(Context ctx) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_UNLOCKED, true)
                .putLong(KEY_LAST_VERIFIED_MS, System.currentTimeMillis())
                .apply();
    }

    private static void clearUnlocked(Context ctx) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_UNLOCKED, false)
                .apply();
    }

    private static void saveGraceHours(Context ctx, int hours) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_GRACE_HOURS, hours)
                .apply();
    }

    private static boolean isWithinOfflineGrace(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long lastVerified = prefs.getLong(KEY_LAST_VERIFIED_MS, 0L);
        if (lastVerified <= 0L) {
            return false;
        }
        int graceHours = prefs.getInt(KEY_GRACE_HOURS, DEFAULT_GRACE_HOURS);
        long now = System.currentTimeMillis();
        if (now + MAX_BACKWARD_CLOCK_SKEW_MS < lastVerified) {
            return false;
        }
        long elapsed = Math.max(0L, now - lastVerified);
        return elapsed <= (long) graceHours * 60L * 60L * 1000L;
    }

    private static boolean isActivityDead(Activity activity) {
        return activity == null || activity.isFinishing() || activity.isDestroyed();
    }

    private static void dismissActiveDialog() {
        AlertDialog d = activeDialog;
        clearDialogRefs();
        if (d != null) {
            try {
                if (d.isShowing()) {
                    d.dismiss();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void exitApp(Activity activity) {
        dismissActiveDialog();
        if (activity != null) {
            activity.finishAffinity();
        }
        System.exit(0);
    }

    private static final class ServerResponse {
        final boolean networkError;
        final String status;
        final String message;
        final int graceHours;

        ServerResponse(boolean networkError, String status, String message, int graceHours) {
            this.networkError = networkError;
            this.status = status;
            this.message = message;
            this.graceHours = graceHours;
        }

        static ServerResponse error(String msg) {
            return new ServerResponse(true, "", msg, -1);
        }

        boolean isUnlocked() {
            return "UNLOCKED".equals(status)
                    || "ALLOW".equals(status)
                    || "ALLOWED".equals(status)
                    || "OK".equals(status)
                    || "SUCCESS".equals(status)
                    || "ACTIVE".equals(status);
        }

        boolean isRevoked() {
            return "REVOKED".equals(status)
                    || "BANNED".equals(status)
                    || "BLOCKED".equals(status);
        }
    }
}
