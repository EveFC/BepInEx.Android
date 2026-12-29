package com.bepinex.android.tools;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;
import android.system.Os;
import android.util.Log;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.regex.Pattern;

/** Private, bounded records for the current and previous game processes. */
final class CrashReport {
    static final String NAME = "BepInEx-report.txt";
    private static final String[] LOGS = {"launcher.txt", "native.txt", "managed-old.txt", "managed.txt"};
    private static final Pattern SECRET = Pattern.compile(
        "(?i)https?://\\S+|\\b(?:authorization|cookie|[\\w-]*(?:token|password|secret|session[_-]?id|api[_-]?key))" +
        "[\"']?\\h*[:=].*|\\bbearer\\h+\\S+|\\b[\\w.+%-]+@[\\w.-]+\\.[a-z]{2,}");
    private static volatile File active;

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
                for (String name : LOGS) Files.deleteIfExists(new File(previous, name).toPath());
                for (String name : new String[]{"process", "ready", "failed", "exit.txt"})
                    Files.deleteIfExists(new File(previous, name).toPath());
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

            PackageInfo pkg = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            log("Starting " + pkg.packageName + " " + pkg.versionName + " (" + pkg.getLongVersionCode() + ")" +
                "\nAndroid " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), " +
                Build.MANUFACTURER + " " + Build.MODEL + ", " + Build.SUPPORTED_ABIS[0]);
        } catch (Exception e) {
            Log.w("NextBep", "Could not start diagnostics", e);
        }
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
        if (active == null) return;
        try { new File(active, "ready").createNewFile(); }
        catch (IOException ignored) { }
    }

    static void failure(String stage, Throwable error) {
        if (active == null) return;
        try {
            new File(active, "failed").createNewFile();
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            log(stage + "\n" + trace);
        } catch (Exception ignored) { }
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
            for (ApplicationExitInfo info : manager.getHistoricalProcessExitReasons(app.getPackageName(), pid, 4)) {
                if (info.getPid() != pid || info.getTimestamp() < started ||
                        !process[2].equals(info.getProcessName())) continue;
                int reason = info.getReason();
                String label = problem(reason);
                String exit = (label == null ? "Exit reason " + reason : label) +
                    ", status " + info.getStatus() + " at " + Instant.ofEpochMilli(info.getTimestamp());
                Files.write(new File(dir, "exit.txt").toPath(), exit.getBytes(StandardCharsets.UTF_8));
                return reason;
            }
            return null;
        }
    }

    static boolean needsAttention(File dir, Integer reason) {
        if (new File(dir, "failed").exists()) return true;
        if (reason != null && reason != ApplicationExitInfo.REASON_UNKNOWN) return problem(reason) != null;
        // Without exit history we can only tell that startup was interrupted.
        return new File(dir, "process").isFile() && !new File(dir, "ready").exists();
    }

    static boolean checkPrevious(Context app) {
        File dir = new File(root(app), "current");
        if (active != null || !dir.isDirectory()) return false;
        Integer reason = null;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                reason = ExitHistory.lookup(app, dir);
            } catch (IOException | RuntimeException ignored) { }
        }
        return needsAttention(dir, reason);
    }

    private static String read(File dir, String name) throws IOException {
        File file = new File(dir, name);
        if (!file.isFile()) return "";
        if (file.length() > 65536) return "[oversized record omitted]\n";
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    static byte[] render(File root, boolean includePrevious) throws IOException {
        StringBuilder text = new StringBuilder();
        for (String name : new String[]{"current", "previous"}) {
            File dir = new File(root, name);
            if (!dir.isDirectory()) continue;
            text.append("=== BepInEx Android / ").append(name).append(" session ===\n");
            String exit = read(dir, "exit.txt");
            if (!exit.isEmpty()) text.append("Android: ").append(exit).append('\n');
            text.append("Chainloader completed: ").append(new File(dir, "ready").exists()).append('\n');
            for (String file : LOGS) text.append(read(dir, file));
            if (!includePrevious) break;
            text.append('\n');
        }
        return SECRET.matcher(text).replaceAll("[redacted]").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] snapshot(Context app, boolean manual) throws IOException {
        return render(root(app), manual);
    }
}
