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

    public static FusionConfig prepare(Activity activity) throws Exception {
        if (activity == null) throw new IllegalStateException("No Unity activity");
        Context app = activity.getApplicationContext();
        Properties props = Payload.properties(app, "standalone.properties");
        File dir = new File(app.getFilesDir(), "standalone");
        File shared = sharedRoot(app);
        File bep = shared != null ? shared : new File(dir, "BepInEx");
        long page = Os.sysconf(OsConstants._SC_PAGESIZE);
        Log.i("NextBep", "page=" + page + " BepInEx=" + bep);

        // Native Unity startup runs in parallel. The native loader waits before starting CoreCLR.
        pending = new FutureTask<>(() -> {
            Payload.prepare(app, dir, bep, shared != null, props.getProperty("id"), page);
            Log.i("NextBep", "payload available");
            return null;
        });
        new Thread(pending, "PrepareBepInEx").start();

        FusionConfig cfg = new FusionConfig();
        cfg.gameLibraryDirectory = cfg.appLibraryDirectory = app.getApplicationInfo().nativeLibraryDir;
        cfg.appDataDirectory = dir.getAbsolutePath();
        cfg.codeCacheDirectory = app.getCodeCacheDir().getAbsolutePath();
        cfg.bepInExDirectory = bep.getAbsolutePath();
        cfg.dotnetDirectory = new File(dir, "dotnet").getAbsolutePath();
        cfg.unityDataDirectory = new File(dir, "bin/Data").getAbsolutePath();
        cfg.unityVersion = props.getProperty("unity");
        return cfg;
    }
}

final class JniBridge {
    public static void SetLoadingState(Activity a, boolean on) { Log.i("NextBep", "loading=" + on); }
    public static void SetLoadingText(Activity a, String s) { Log.i("NextBep", s); }
}
