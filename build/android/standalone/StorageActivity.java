package com.bepinex.android.tools;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Toast;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Collections;

/** Resolve the storage choice before Unity loads its native libraries. */
public final class StorageActivity extends Activity {
    private static final int MANAGE_FILES = 1;
    private static final int SAVE_REPORT = 2;
    private static final String REPORT = "com.bepinex.android.tools.REPORT";
    private byte[] report;

    static boolean hasAccess(Context app) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && app.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && (Build.VERSION.SDK_INT < 29 || Environment.isExternalStorageLegacy());
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean manual = REPORT.equals(getIntent().getAction());
        if (!manual) installShortcut(getApplicationContext());

        new Thread(() -> {
            try {
                // The shortcut may be the first launch after a native crash.
                if (CrashReport.needsReportDialog(this) || manual) {
                    byte[] snapshot = CrashReport.snapshot(this, manual);
                    if (snapshot.length > 0) {
                        runOnUiThread(() -> offerReport(snapshot, manual));
                        return;
                    }
                }
            } catch (IOException | RuntimeException ignored) { }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (manual) {
                    Toast.makeText(this, "No report available.", Toast.LENGTH_LONG).show();
                    finish();
                } else chooseStorage();
            });
        }, "CheckBepInExReport").start();
    }

    private static void installShortcut(Context app) {
        new Thread(() -> {
            try {
                ShortcutManager manager = app.getSystemService(ShortcutManager.class);
                for (ShortcutInfo item : manager.getDynamicShortcuts())
                    if (REPORT.equals(item.getId())) return;
                Intent show = new Intent(app, StorageActivity.class).setAction(REPORT)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                ShortcutInfo shortcut = new ShortcutInfo.Builder(app, REPORT)
                    .setShortLabel("Crash report")
                    .setIcon(Icon.createWithResource(app, android.R.drawable.ic_menu_send))
                    .setIntent(show).build();
                manager.addDynamicShortcuts(Collections.singletonList(shortcut));
            } catch (RuntimeException ignored) { /* Shortcuts are optional on some launchers. */ }
        }, "BepInExShortcut").start();
    }

    private void offerReport(byte[] snapshot, boolean manual) {
        if (isFinishing() || isDestroyed()) return;
        report = snapshot;
        String intro = manual ? "This report covers up to two recent game sessions."
            : "The last game session had a problem or stopped during startup.";
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("BepInEx crash report")
            .setMessage(intro + "\n\nShare a text file with support or save it for later. " +
                "It includes device and game versions, startup details and error messages. " +
                "Errors may contain personal information. Nothing is sent automatically.")
            .setPositiveButton("Share report", null)
            .setNeutralButton("Save", null)
            .setNegativeButton(manual ? "Close" : "Continue", (d, which) -> {
                if (manual) finish();
                else chooseStorage();
            })
            .setOnCancelListener(d -> finish())
            .show();
        // Keep the dialog available after returning from the chooser, including cancellation.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> shareReport());
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            try {
                startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, CrashReport.NAME), SAVE_REPORT);
            } catch (ActivityNotFoundException | SecurityException e) {
                Toast.makeText(this, "Could not open the file picker. Try Share report.", Toast.LENGTH_LONG).show();
            }
        });
    }

    private void shareReport() {
        try {
            Uri uri = ReportProvider.publish(this, report);
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(CrashReport.NAME, uri));
            startActivity(Intent.createChooser(send, "Share report"));
        } catch (IOException | RuntimeException e) {
            Toast.makeText(this, "Could not share the report. Try Save.", Toast.LENGTH_LONG).show();
        }
    }

    private void saveReport(Uri uri) {
        byte[] selected = report;
        new Thread(() -> {
            try {
                // Android can recreate this activity while the document picker is in front.
                byte[] content = selected != null ? selected
                    : CrashReport.snapshot(this, REPORT.equals(getIntent().getAction()));
                if (!"content".equals(uri.getScheme()) || content.length == 0) throw new IOException();
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new IOException();
                    out.write(content);
                }
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> Toast.makeText(this, "Could not save the report.", Toast.LENGTH_LONG).show());
                return;
            }
            runOnUiThread(() -> Toast.makeText(this, "Report saved.", Toast.LENGTH_SHORT).show());
        }, "SaveBepInExReport").start();
    }

    private void chooseStorage() {
        if (hasAccess(this)) {
            launch();
        } else {
            offerStorage();
        }
    }

    private void offerStorage() {
        boolean modern = Build.VERSION.SDK_INT >= 30;
        String instructions = modern ? "allow All files access in Settings, then return here."
                                     : "allow storage access when Android asks.";
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle("BepInEx storage")
            .setMessage("To use BepInEx_Android/" + getPackageName() +
                "/BepInEx, " + instructions + "\n\n" +
                "This gives the game and its plugins broad access to shared files. " +
                "Only install trusted plugins.\n\n" +
                "Private storage uses Android/data/" + getPackageName() +
                "/files/BepInEx without requesting storage access.")
            .setPositiveButton(modern ? "Open settings" : "Continue", (dialog, which) -> requestStorage())
            .setNegativeButton("Use private storage", (dialog, which) -> launch())
            .setOnCancelListener(d -> finish());
        if (CrashReport.available(this)) {
            builder.setNeutralButton("Crash report", (d, which) -> {
                startActivity(new Intent(this, StorageActivity.class).setAction(REPORT));
                finish();
            });
        }
        builder.show();
    }

    private void requestStorage() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE}, MANAGE_FILES);
            return;
        }
        try {
            startActivityForResult(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", getPackageName(), null)), MANAGE_FILES);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                    MANAGE_FILES);
            } catch (ActivityNotFoundException | SecurityException missing) {
                Toast.makeText(this, "All files access settings are unavailable.", Toast.LENGTH_LONG).show();
                offerStorage();
            }
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SAVE_REPORT) {
            if (result == RESULT_OK && data != null && data.getData() != null) saveReport(data.getData());
            return;
        }
        handleResult(request);
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        super.onRequestPermissionsResult(request, names, results);
        handleResult(request);
    }

    private void handleResult(int request) {
        if (request != MANAGE_FILES || isFinishing()) return;
        if (hasAccess(this)) launch();
        else offerStorage();
    }

    private void launch() {
        CrashReport.begin(getApplicationContext());
        Intent game = new Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(this, "com.unity3d.player.UnityPlayerActivity");
        startActivity(game);
        finish();
    }
}
