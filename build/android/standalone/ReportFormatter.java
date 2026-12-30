package com.bepinex.android.tools;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One offline formatter for automatic exports, Share and Save. No live device state. */
final class ReportFormatter {
    private static final String RULE = "============================================================\n";
    private static final String DIVIDER = "------------------------------------------------------------\n";
    private static final Pattern SECRET = Pattern.compile(
        "(?i)https?://\\S+|\\b(?:authorization|cookie|[\\w-]*(?:token|password|secret|session[_-]?id|api[_-]?key))" +
        "[\"']?\\h*[:=].*|\\bbearer\\h+\\S+|\\b[\\w.+%-]+@[\\w.-]+\\.[a-z]{2,}");
    private static final Pattern SOURCE = Pattern.compile("(\\) in )[^\\r\\n]*[/\\\\]([^/\\\\\\r\\n]+:line \\d+)");
    private static final Pattern MANAGED_FRAME = Pattern.compile("(?m)^\\s*at (.+)$");
    private static final Pattern NATIVE_FRAME = Pattern.compile("^(#\\d+) pc ([0-9a-f]{16})  (.+)$");
    private static final Pattern EXCEPTION = Pattern.compile("^([\\w.$+]+(?:Exception|Error))(?::|$)");

    private final StringBuilder out;
    private final Properties env = new Properties();
    private final boolean ready, failed;
    private final String exit, launcher, nativeLog, managedLog, plugins;
    private final String[] stage;
    private final Issue managed, java;
    private final List<Frame> frames = new ArrayList<>();
    private final StringBuilder trace = new StringBuilder();
    private String signal = "";

    static String read(File dir, String name) throws IOException {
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
            if (text.length() != 0) text.append('\n');
            new ReportFormatter(dir, text).session(name);
            if (!includePrevious) break;
        }
        // Filter once more after assembling fields, including older sessions and raw logs.
        return clean(text.toString()).getBytes(StandardCharsets.UTF_8);
    }

    private static String clean(String text) {
        return SECRET.matcher(SOURCE.matcher(text).replaceAll("$1$2")).replaceAll("[redacted]");
    }

    private ReportFormatter(File dir, StringBuilder out) throws IOException {
        this.out = out;
        ready = new File(dir, "ready").isFile();
        failed = new File(dir, "failed").isFile();
        try {
            env.load(new StringReader(read(dir, "environment.properties")));
        } catch (IllegalArgumentException ignored) { /* Interrupted properties write. */ }
        stage = (read(dir, "stage.txt") + "\n\n\n").split("\n", 5);
        exit = read(dir, "exit.txt").trim();
        launcher = read(dir, "launcher.txt");
        nativeLog = read(dir, "native.txt");
        managedLog = read(dir, "managed-old.txt") + read(dir, "managed.txt");
        plugins = read(dir, "plugins.txt");
        managed = Issue.readFrom(dir, "managed-failure.txt");
        java = Issue.readFrom(dir, "java-failure.txt");

        for (String line : read(dir, "backtrace.txt").split("\n")) {
            if (line.isEmpty()) continue;
            if (line.startsWith("Signal: ")) signal = line.substring(8);
            Matcher match = NATIVE_FRAME.matcher(line.trim());
            if (match.matches()) {
                Frame frame = new Frame(match);
                frames.add(frame);
                frame.append(trace);
            } else {
                // Keep the thread, fault address, truncation notice and unfamiliar formats.
                trace.append(line).append('\n');
            }
        }
    }

    private void session(String name) {
        out.append(RULE).append("BepInEx.Android Crash Report / ").append(name).append(" session\n").append(RULE);
        section("Crash Summary");
        summary();

        section("Game and Device");
        field("Package", env.getProperty("package"));
        field("Game version", env.getProperty("game"));
        field("Unity", env.getProperty("unity"));
        field("Device", env.getProperty("device"));
        field("Android", env.getProperty("android"));
        field("Architecture", env.getProperty("abi"));
        field("Page size", env.getProperty("page"));
        if (env.isEmpty()) out.append("No separate device record. See the launcher log if available.\n");

        section("BepInEx");
        field("Release", env.getProperty("release"));
        field("Core version", stage[1]);
        field("Runtime", stage[2].isEmpty() ? "Not recorded" : stage[2]);
        field("Storage", env.getProperty("storage"));
        field("Build ID", env.getProperty("id"));
        field("Chainloader", ready ? "Completed" : "Incomplete");
        if (!plugins.isEmpty()) block("Loaded Plugins at Startup", plugins);

        if (java != null) issue("Java Exception", java);
        if (managed != null) issue(EXCEPTION.matcher(managed.detail).find() ? "Managed Exception" : "Managed Error", managed);
        else block("Managed Exception", stage[0].isEmpty() && !managedLog.isEmpty() ?
            "See the managed logs from this older session." : "No managed exception was recorded.");
        block("Native Backtrace", trace.length() != 0 ? trace.toString() :
              exit.startsWith("Native crash") ? "Native backtrace unavailable." : "No native backtrace was recorded.");
        block("Launcher Logs", launcher);
        block("Native Logs", nativeLog);
        // Avoid copying the complete stack twice. Keep the original timestamp,
        // source and first line in the log, and retain all other exceptions.
        String recent = managedLog;
        if (managed != null && managed.detail.contains("\n"))
            recent = clean(recent).replace(managed.detail, managed.detail.split("\\r?\\n", 2)[0] + " [see above]");
        block("Managed Logs", recent);
        out.append('\n').append(RULE).append("End of Report\n").append(RULE);
    }

    private void section(String title) {
        out.append("\n[").append(title).append("]\n").append(DIVIDER);
    }

    private void block(String title, String text) {
        if (text.isEmpty()) return;
        section(title);
        out.append(text.trim()).append('\n');
    }

    private void field(String label, String value) {
        if (value == null || value.isEmpty()) return;
        out.append(label);
        for (int i = label.length(); i < 17; i++) out.append(' ');
        out.append(value).append('\n');
    }

    private String phase() {
        if (!stage[0].isEmpty()) return stage[0];
        if (ready) return "Runtime";
        if (!managedLog.isEmpty()) return "Managed startup";
        if (nativeLog.contains("[BepInEx.NET")) return "Runtime initialization";
        for (Frame frame : frames)
            if (frame.module.equals("libnextbep.so") && frame.function.contains("try_hook_libunity"))
                return "Loading Unity";
        return nativeLog.isEmpty() ? "Launcher" : "Native bootstrap";
    }

    private void summary() {
        // Android's termination record takes precedence over earlier, possibly
        // recoverable plugin errors. Keep those events in their own sections.
        Issue event = null;
        String type, description;
        String stageName = phase();
        boolean unhandled = managed != null && managed.kind.equals("Unhandled managed exception");
        boolean nativeCrash = !frames.isEmpty() || exit.startsWith("Native crash");
        if (nativeCrash) {
            type = "Native crash";
            if (unhandled) {
                description = "The session recorded both an unhandled managed exception and a native crash.";
            } else if (stageName.equals("Loading Unity")) {
                description = "The game stopped while the launcher was loading Unity.";
            } else {
                description = ready ? "The game stopped after BepInEx finished startup." :
                    "The game stopped before BepInEx finished startup.";
            }
        } else if (exit.startsWith("App not responding")) {
            type = "App not responding (ANR)";
            description = "Android reported that the game stopped responding.";
        } else if (exit.startsWith("Java crash") || (java != null && java.kind.equals("Uncaught Java exception"))) {
            type = "Java crash";
            description = "The game stopped with a Java exception.";
            event = java;
        } else if (unhandled) {
            type = managed.kind;
            description = "A managed exception went unhandled " + (ready ? "after startup." : "during startup.");
            event = managed;
        } else if (java != null || exit.startsWith("Initialization failed") ||
                   nativeLog.contains("[BepInEx.NET error]")) {
            type = "Initialization failure";
            description = "The launcher or managed runtime failed to initialize.";
            event = java;
        } else if (managed != null && (managed.kind.equals("Preloader failed") || managed.kind.equals("Chainloader failed"))) {
            type = "Initialization failure";
            description = "BepInEx could not finish startup.";
            event = managed;
        } else if (managed != null) {
            event = managed;
            type = event.kind;
            description = type.equals("Plugin load failed") ? "BepInEx could not load a plugin." :
                "The managed runtime logged an error.";
        } else if (!ready && (failed || exit.isEmpty())) {
            type = "Startup incomplete";
            description = "Startup was not confirmed. No specific crash reason was recorded.";
        } else if (failed) {
            type = "Reported error";
            description = "An error was recorded without a specific crash reason.";
        } else {
            type = "No crash recorded";
            description = "No crash was identified in this session.";
        }

        out.append(description).append("\n\n");
        field("Type", type);
        field("Stage", event != null && !event.phase.isEmpty() ? event.phase : stageName);
        String[] termination = exit.split("\n", 2)[0].split(" at ", 2);
        if (termination.length == 2) field("Exit time (UTC)", termination[1]);
        field("Android exit", termination[0]);
        if (event != null) {
            if (!type.equals(event.kind)) field("Event", event.kind);
            field("Event time (UTC)", event.time);
            field("Plugin", event.plugin);
            event.summarize(this);
        } else {
            field("Loading plugin", stage[3]);
        }
        if (!nativeCrash) return;

        field("Signal", signal);
        if (!frames.isEmpty()) field("Top frame", frames.get(0).summary());
        for (Frame frame : frames) {
            if (frame.module.equals("libmain.so") || frame.module.equals("libnextbep.so")) {
                field("First BepInEx", frame.summary());
                break;
            }
        }
        if (unhandled) {
            field("Managed event", managed.kind);
            field("Event time (UTC)", managed.time);
            field("Plugin", managed.plugin);
            managed.summarize(this);
        }
    }

    private void issue(String title, Issue issue) {
        section(title);
        field("Event", issue.kind);
        field("Time (UTC)", issue.time);
        field("Stage", issue.phase);
        field("Plugin", issue.plugin);
        out.append('\n').append(issue.detail).append('\n');
    }

    private static final class Issue {
        final String kind, time, phase, plugin, detail;

        static Issue readFrom(File dir, String file) throws IOException {
            String[] parts = read(dir, file).split("\n", 5);
            return parts.length == 5 ? new Issue(parts) : null;
        }

        Issue(String[] parts) {
            kind = parts[0];
            time = parts[1];
            phase = parts[2];
            plugin = parts[3];
            detail = clean(parts[4]).trim();
        }

        void summarize(ReportFormatter report) {
            String first = detail.split("\\r?\\n", 2)[0];
            Matcher exception = EXCEPTION.matcher(first);
            if (exception.find()) {
                report.field("Exception", exception.group(1));
                first = first.substring(exception.end()).trim();
            }
            report.field("Message", first.length() > 180 ? first.substring(0, 180) + "..." : first);
            Matcher frame = MANAGED_FRAME.matcher(detail);
            if (!frame.find()) return;
            String method = frame.group(1);
            int at = method.lastIndexOf(") in ");
            if (at < 0) {
                report.field("Exception frame", method);
            } else {
                report.field("Function", method.substring(0, at + 1));
                report.field("Source", method.substring(at + 5).replace(":line ", ":"));
            }
        }
    }

    // Parse the bounded, module-relative frame records written by NativeCrashTrace.
    // Keep the original function, byte offset, relative PC and build ID in the detail.
    private static final class Frame {
        final String index, pc, module, function, source, buildId;

        Frame(Matcher match) {
            index = match.group(1);
            pc = "0x" + match.group(2);
            String rest = match.group(3);
            int id = rest.lastIndexOf(" (BuildId: ");
            buildId = id >= 0 && rest.endsWith(")") ? rest.substring(id + 11, rest.length() - 1) : "";
            if (!buildId.isEmpty()) rest = rest.substring(0, id);
            int line = rest.lastIndexOf(" at ");
            source = line < 0 ? "" : rest.substring(line + 4);
            if (line >= 0) rest = rest.substring(0, line);
            int symbol = rest.indexOf(" (");
            function = symbol >= 0 && rest.endsWith(")") ? rest.substring(symbol + 2, rest.length() - 1) : "";
            module = function.isEmpty() ? rest : rest.substring(0, symbol);
        }

        String summary() {
            int args = function.indexOf('(');
            String name = args > 0 ? function.substring(0, args) + "()" : function;
            return index + " " + module + " " + (name.isEmpty() ? "+ " + pc : name) +
                   (source.isEmpty() ? "" : " at " + source);
        }

        void append(StringBuilder text) {
            text.append('\n').append(index).append("  ").append(module).append('\n');
            if (!function.isEmpty()) text.append("     Function    ").append(function).append('\n');
            if (!source.isEmpty()) text.append("     Source      ").append(source).append('\n');
            text.append("     PC          ").append(pc).append('\n');
            if (!buildId.isEmpty()) text.append("     Build ID    ").append(buildId).append('\n');
        }
    }
}
