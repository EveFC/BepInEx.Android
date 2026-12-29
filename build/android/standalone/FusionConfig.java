package com.bepinex.android.tools;

import android.app.Activity;
import android.content.Context;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.FutureTask;

/** Fields and method names are part of the standalone launcher's JNI interface. */
public final class FusionConfig {
    public boolean isIl2Cpp2Mono = false, useOriginalLibUnity = true;
    public String gameLibraryDirectory, appLibraryDirectory, appDataDirectory,
        codeCacheDirectory, bepInExDirectory, dotnetDirectory, unityDataDirectory, unityVersion;
    public String[] fusionVariables = {}, auxiliaryPluginFolders = {};
    public Map<String,String> il2cppApiMap = Collections.emptyMap();

    private static volatile FutureTask<Void> pending;

    public static void awaitPayload() throws Exception {
        pending.get();
    }

    private static File sharedRoot(Context app) {
        if (!StorageActivity.hasAccess(app) ||
                !Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) return null;

        File storage = Environment.getExternalStorageDirectory();
        File root = new File(storage, "BepInEx_Android/" + app.getPackageName() + "/BepInEx");
        try {
            if (root.getCanonicalPath().equals(root.getAbsolutePath()) &&
                    (root.isDirectory() || root.mkdirs()) && root.canWrite()) return root;
        } catch (IOException | SecurityException e) {
            Log.w("NextBep", "Cannot open shared folder", e);
        }
        Log.w("NextBep", "Shared directory unavailable, using private storage");
        return null;
    }

    private static File externalFiles(Context app) {
        try {
            if (Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState()))
                return app.getExternalFilesDir(null);
        } catch (SecurityException e) {
            Log.w("NextBep", "Cannot access app-specific external storage", e);
        }
        return null;
    }

    public static FusionConfig prepare(Activity activity) throws Exception {
        if (activity == null) throw new IllegalStateException("No Unity activity");
        Context app = activity.getApplicationContext();
        CrashReport.begin(app);
        try {
            return configure(app);
        } catch (Exception e) {
            CrashReport.failure("Launcher configuration failed", e);
            throw e;
        }
    }

    private static FusionConfig configure(Context app) throws Exception {
        Payload.Assets assets = app.getAssets()::open;
        Properties props = Payload.properties(assets, "standalone.properties");
        File dir = new File(app.getFilesDir(), "standalone");
        File shared = sharedRoot(app);
        Payload.Storage storage = Payload.selectStorage(dir, externalFiles(app), shared);
        if (storage.mode.equals("internal"))
            Log.w("NextBep", "App-specific external storage unavailable, using internal storage");

        long page = Os.sysconf(OsConstants._SC_PAGESIZE);
        Log.i("NextBep", "page=" + page + " BepInEx=" + storage.root);
        CrashReport.log("Unity " + props.getProperty("unity") + ", page=" + page +
            ", storage=" + storage.mode + ", build=" + props.getProperty("id"));

        // Native Unity startup runs in parallel. The native loader waits before starting CoreCLR.
        pending = new FutureTask<>(() -> {
            try {
                if (storage.importFrom != null)
                    Log.i("NextBep", "Importing missing config, plugins and patchers from " + storage.importFrom);
                int installed = Payload.prepare(assets, dir, storage, props.getProperty("id"), page);
                Log.i("NextBep", "shared=" + (shared != null) + " files installed=" + installed);
            } catch (Exception e) {
                CrashReport.failure("Payload preparation failed", e);
                throw e;
            }
            CrashReport.log("Payload available");
            Log.i("NextBep", "payload available");
            return null;
        });
        new Thread(pending, "PrepareBepInEx").start();

        FusionConfig cfg = new FusionConfig();
        cfg.gameLibraryDirectory = cfg.appLibraryDirectory = app.getApplicationInfo().nativeLibraryDir;
        cfg.appDataDirectory = dir.getAbsolutePath();
        cfg.codeCacheDirectory = app.getCodeCacheDir().getAbsolutePath();
        cfg.bepInExDirectory = storage.root.getAbsolutePath();
        cfg.dotnetDirectory = new File(dir, "dotnet").getAbsolutePath();
        cfg.unityDataDirectory = new File(dir, "bin/Data").getAbsolutePath();
        cfg.unityVersion = props.getProperty("unity");
        return cfg;
    }
}

final class JniBridge {
    public static void SetLoadingState(Activity a, boolean on) {
        Log.i("NextBep", "loading=" + on);
        if (!on) CrashReport.finished();
    }

    public static void SetLoadingText(Activity a, String s) {
        Log.i("NextBep", s);
        CrashReport.log(s);
    }
}
