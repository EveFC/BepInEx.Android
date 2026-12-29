package com.bepinex.android.tools;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Toast;

/** Resolve the storage choice before Unity loads its native libraries. */
public final class StorageActivity extends Activity {
    private static final int MANAGE_FILES = 1;

    static boolean hasAccess(Context app) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && app.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && (Build.VERSION.SDK_INT < 29 || Environment.isExternalStorageLegacy());
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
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
        new AlertDialog.Builder(this)
            .setTitle("BepInEx storage")
            .setMessage("To use BepInEx_Android/" + getPackageName() +
                "/BepInEx, " + instructions + "\n\n" +
                "This gives the game and its plugins broad access to shared files. " +
                "Only install trusted plugins.\n\n" +
                "Private storage uses Android/data/" + getPackageName() +
                "/files/BepInEx without requesting storage access.")
            .setPositiveButton(modern ? "Open settings" : "Continue", (dialog, which) -> requestStorage())
            .setNegativeButton("Use private storage", (dialog, which) -> launch())
            .setOnCancelListener(dialog -> finish())
            .show();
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
        Intent game = new Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(this, "com.unity3d.player.UnityPlayerActivity");
        startActivity(game);
        finish();
    }
}
