package com.bepinex.android.tools;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.FileObserver;
import android.os.Process;
import android.system.Os;
import android.util.Log;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bepinex.android.tools.ReportFormatter.read;

/** Private, bounded records for the current and previous game processes. */
final class CrashReport {
    static final String NAME = "BepInEx-report.txt";
    private static final String BACKTRACE = "backtrace.txt";
    private static final String[] RECORDS = {BACKTRACE, "launcher.txt", "native.txt", "managed-old.txt",
        "managed.txt", "environment.properties", "stage.txt", "plugins.txt", "java-failure.txt",
        "managed-failure.txt", "process", "ready", "failed", "exit.txt"};
    private static final Properties environment = new Properties();
    private static volatile File active;
    private static FileObserver failureObserver;
    private static boolean previousHandled;

    private static File root(Context app) {
        return new File(app.getNoBackupFilesDir(), "bepinex-reports");
    }

    static boolean available(Context app) {
        return new File(root(app), "current").isDirectory();
    }

    // Only rotate when actually starting Unity. Reopening the dialog must not discard a crash.
    static File rotate(File root) throws IOException {
        File current = new File(root, "current");
        File previous = new File(root, "previous");
        if (current.isDirectory()) {
            if (previous.isDirectory()) {
                for (String name : RECORDS) Files.deleteIfExists(new File(previous, name).toPath());
                Files.delete(previous.toPath());
            }
            Files.move(current.toPath(), previous.toPath());
        }
        Files.createDirectories(current.toPath());
        return current;
    }

    static synchronized void begin(Context app) {
        if (active != null) return;
        try {
            // Direct Unity launches can bypass StorageActivity. Also retry after a new storage grant.
            needsReportDialog(app);
            File dir = rotate(root(app));
            String process = Process.myPid() + "\n" + System.currentTimeMillis() + "\n" + Application.getProcessName();
            Files.write(new File(dir, "process").toPath(), process.getBytes(StandardCharsets.UTF_8));
            active = dir;
            Os.setenv("BEPINEX_REPORT_DIR", dir.getAbsolutePath(), true);

            Thread.UncaughtExceptionHandler original = Thread.getDefaultUncaughtExceptionHandler();
            if (original != null) {
                Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                    try { failure("Uncaught Java exception", error); }
                    finally { original.uncaughtException(thread, error); }
                });
            }

            if (StorageActivity.hasAccess(app)) watchFailures(app, dir);
            PackageInfo pkg = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            environment.setProperty("package", pkg.packageName);
            environment.setProperty("game", pkg.versionName + " (" + pkg.getLongVersionCode() + ")");
            environment.setProperty("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
            environment.setProperty("device", Build.MANUFACTURER + " " + Build.MODEL);
            environment.setProperty("abi", Build.SUPPORTED_ABIS[0]);
            saveEnvironment();
            log("Starting " + pkg.packageName);
        } catch (Exception e) {
            Log.w("NextBep", "Could not start diagnostics", e);
        }
    }

    static synchronized void configured(Properties props, long page, String storage) {
        if (active == null) return;
        for (String key : new String[]{"unity", "id", "release"}) {
            String value = props.getProperty(key);
            if (value != null) environment.setProperty(key, value);
        }
        environment.setProperty("page", page + " bytes");
        environment.setProperty("storage", storage);
        saveEnvironment();
        log("Launcher configured");
    }

    private static void saveEnvironment() {
        // Snapshot the crashing build. The APK or OS can change before the next launch.
        try (OutputStream out = new FileOutputStream(new File(active, "environment.properties"))) {
            environment.store(out, null);
        } catch (IOException ignored) { }
    }

    static synchronized void log(String message) {
        if (active == null || message == null) return;
        File file = new File(active, "launcher.txt");
        if (file.length() >= 16384) return;
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            if (message.length() > 8192) message = message.substring(0, 8192) + " [truncated]";
            out.write((Instant.now() + " " + message + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
    }

    // Legacy APKs converted by bundle.py can have an older managed runtime.
    static void finished() {
        if (active == null || new File(active, "stage.txt").exists()) return;
        try { new File(active, "ready").createNewFile(); }
        catch (IOException ignored) { }
    }

    static void failure(String stage, Throwable error) {
        if (active == null) return;
        try {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            String detail = trace.toString();
            if (detail.length() > 8192) detail = detail.substring(0, 8192) + " [truncated]";
            // Same four-line header as AndroidCrashReport.Record. An uncaught exception
            // can happen at any stage, including long after the launcher has returned.
            String phase = stage.equals("Uncaught Java exception") ? "" : "Launcher";
            String record = stage + "\n" + Instant.now() + "\n" + phase + "\n\n" + detail;
            Files.write(new File(active, "java-failure.txt").toPath(), record.getBytes(StandardCharsets.UTF_8));
            log(stage);
            Files.write(new File(active, "failed").toPath(), new byte[0]);
        } catch (Exception ignored) { }
    }

    // The Java, native and managed writers close "failed" after recording their error.
    // Keep the observer alive and do the actual export off Android's shared observer thread.
    @SuppressWarnings("deprecation") // Android 9 requires the String constructor.
    private static void watchFailures(Context app, File dir) {
        failureObserver = new FileObserver(dir.getAbsolutePath(), FileObserver.CLOSE_WRITE) {
            private final AtomicInteger pending = new AtomicInteger();

            @Override public void onEvent(int event, String path) {
                if (!"failed".equals(path) || pending.getAndIncrement() != 0) return;
                new Thread(() -> {
                    // Coalesce bursts but don't miss errors written during an export.
                    int batch;
                    do {
                        batch = pending.get();
                        saveShared(app);
                    } while (pending.addAndGet(-batch) != 0);
                }, "SaveBepInExFailure").start();
            }
        };
        failureObserver.startWatching();
    }

    private static boolean saveShared(Context app) {
        try {
            File shared = FusionConfig.sharedRoot(app);
            if (shared == null) return false;
            File file = new File(shared, NAME);
            if (Files.isSymbolicLink(file.toPath())) return false;

            // Use the same filtered, single-session text as the manual crash dialog.
            byte[] report = snapshot(app, false);
            if (report.length == 0) return false;
            Payload.install(new ByteArrayInputStream(report), file);
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w("NextBep", "Could not save the shared crash report", e);
            return false;
        }
    }

    // A hard crash can kill the observer. Recover before rotating, including Android's exit reason.
    static synchronized boolean needsReportDialog(Context app) {
        if (active != null || previousHandled) return false;
        if (checkPrevious(app) && !saveShared(app)) return true;
        previousHandled = true;
        return false;
    }

    // Only constants are inlined on Android 9/10. Keep API 30 method calls in the nested class.
    static String problem(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_CRASH: return "Java crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "Native crash";
            case ApplicationExitInfo.REASON_ANR: return "App not responding";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "Initialization failed";
            default: return null;
        }
    }

    private static final class ExitHistory {
        static Integer lookup(Context app, File dir) throws IOException {
            String[] process = read(dir, "process").split("\n");
            int pid = Integer.parseInt(process[0]);
            long started = Long.parseLong(process[1]);
            ActivityManager manager = app.getSystemService(ActivityManager.class);
            ApplicationExitInfo exit = null;
            boolean hasTrace = false;
            for (ApplicationExitInfo info : manager.getHistoricalProcessExitReasons(app.getPackageName(), pid, 4)) {
                if (info.getPid() != pid || info.getTimestamp() < started ||
                        !process[2].equals(info.getProcessName())) continue;
                if (exit == null) exit = info;
                if (Build.VERSION.SDK_INT < 31) break;

                // Android 12 can return separate process-death and tombstone records for one crash.
                // Keep the exit status and try every matching native record until we find the trace.
                if (info.getReason() != ApplicationExitInfo.REASON_CRASH_NATIVE) continue;
                if (exit.getReason() != ApplicationExitInfo.REASON_CRASH_NATIVE) exit = info;
                if (saveBacktrace(app, info, dir)) {
                    hasTrace = true;
                    break;
                }
            }
            if (exit == null) return null;

            int reason = exit.getReason();
            String label = problem(reason);
            String text = (label == null ? "Exit reason " + reason : label) +
                ", status " + exit.getStatus() + " at " + Instant.ofEpochMilli(exit.getTimestamp());
            if (Build.VERSION.SDK_INT >= 31 && reason == ApplicationExitInfo.REASON_CRASH_NATIVE && !hasTrace)
                text += "\nNative backtrace unavailable";
            Files.write(new File(dir, "exit.txt").toPath(), text.getBytes(StandardCharsets.UTF_8));
            return reason;
        }

        private static boolean saveBacktrace(Context app, ApplicationExitInfo info, File dir) {
            // The system can evict the tombstone between opening the dialog and granting storage.
            File file = new File(dir, BACKTRACE);
            if (file.length() > 0) return true;
            try (InputStream in = info.getTraceInputStream()) {
                if (in == null) return false;
                String trace = NativeCrashTrace.parse(in, info.getPid(), app.getAssets()::open);
                if (trace == null) return false;
                Files.write(file.toPath(), trace.getBytes(StandardCharsets.UTF_8));
                return true;
            } catch (IOException | RuntimeException ignored) {
                // Even if the trace is missing or malformed, keep the exit reason and launcher logs.
                return false;
            }
        }
    }

    static boolean needsAttention(File dir, Integer reason) {
        if (new File(dir, "failed").exists() || new File(dir, BACKTRACE).isFile()) return true;
        if (reason != null && reason != ApplicationExitInfo.REASON_UNKNOWN) return problem(reason) != null;
        // Without exit history we can only tell that startup was interrupted.
        return new File(dir, "process").isFile() && !new File(dir, "ready").exists();
    }

    private static boolean checkPrevious(Context app) {
        File dir = new File(root(app), "current");
        if (!dir.isDirectory()) return false;
        Integer reason = null;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                reason = ExitHistory.lookup(app, dir);
            } catch (IOException | RuntimeException ignored) { }
        }
        return needsAttention(dir, reason);
    }

    static byte[] render(File root, boolean includePrevious) throws IOException {
        return ReportFormatter.render(root, includePrevious);
    }

    static byte[] snapshot(Context app, boolean manual) throws IOException {
        return render(root(app), manual);
    }
}
