package com.bepinex.android.tools;

import com.google.protobuf.CodedOutputStream;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;

/** Generate a native crash with stripped frames and read the real maps from the test APK. */
public final class NativeSymbolsTest {
    interface Message {
        void write(CodedOutputStream out) throws IOException;
    }

    static byte[] encode(Message message) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(data);
        message.write(out);
        out.flush();
        return data.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        byte[] tombstone = encode(t -> {
            t.writeUInt32(5, 123);
            t.writeUInt32(6, 456);
            t.writeByteArray(16, encode(entry -> {
                entry.writeUInt32(1, 456);
                entry.writeByteArray(2, encode(thread -> {
                    for (int i = 1; i < args.length; i += 5) {
                        final int k = i;
                        thread.writeByteArray(4, encode(frame -> {
                            frame.writeUInt64(1, Long.parseLong(args[k + 2]));
                            frame.writeString(6, "/data/app/test/" + args[k]);
                            frame.writeString(8, args[k + 1]);
                        }));
                    }
                }));
            }));
        });

        try (ZipFile apk = new ZipFile(args[0])) {
            Payload.Assets assets = name -> apk.getInputStream(apk.getEntry("assets/" + name));
            String trace = NativeCrashTrace.parse(new ByteArrayInputStream(tombstone), 123, assets);
            System.out.print(trace);
            // Exercise the exported text too. The managed error came before the
            // native exit and must not be presented as the cause of that exit.
            Path root = Files.createTempDirectory(Path.of(args[0]).getParent(), "reports");
            Path session = Files.createDirectory(root.resolve("current"));
            Files.writeString(session.resolve("managed-failure.txt"),
                "Plugin load failed\n2026-01-01T00:00:00Z\nPlugin loading\nExample 1.0\n" +
                "System.FormatException: token=private\n   at Example.Load() in C:\\ci\\Plugin.cs:line 20");
            String managed = new String(ReportFormatter.render(root.toFile(), false), StandardCharsets.UTF_8);
            assert managed.contains("Example 1.0") && managed.contains("Plugin.cs:20");
            assert managed.contains("[redacted]") && !managed.contains("private") && !managed.contains("C:\\ci");

            Files.writeString(session.resolve("backtrace.txt"), trace);
            String report = new String(ReportFormatter.render(root.toFile(), false), StandardCharsets.UTF_8);
            String summary = report.substring(0, report.indexOf("[Game and Device]"));
            assert summary.contains("Native crash") && summary.contains("First BepInEx");
            assert !summary.contains("Example") && report.contains("Example 1.0");
            for (int i = 1; i < args.length; i += 5) {
                assert trace.contains(args[i] + " (" + args[i + 3] + "+4) at " + args[i + 4] +
                    " (BuildId: " + args[i + 1] + ")") : "Missing or incorrect symbol for " + args[i];
                assert report.contains(args[i + 1]) && report.contains(args[i + 3] + "+4") &&
                    report.contains(args[i + 4]) && report.contains(String.format("0x%016x", Long.parseLong(args[i + 2])));
            }

            long pc = Long.parseLong(args[3]);
            NativeSymbols symbols = new NativeSymbols(assets);
            assert symbols.describe(args[1], "0".repeat(40), pc, "original", 7).equals(" (original+7)");
            assert symbols.describe(args[1], "", pc, "", 0).isEmpty();
            assert symbols.describe(args[1], args[2], 0, "", 0).isEmpty();
            assert symbols.describe(args[1], args[2], 0x7ffffffe, "", 0).isEmpty();
            assert symbols.describe(args[1], args[2], pc, "", 0).contains(args[5]);
        }

        for (Payload.Assets bad : new Payload.Assets[]{
                name -> { throw new FileNotFoundException(); },
                name -> new ByteArrayInputStream(new byte[]{'B', 'P', 'S', '1'})}) {
            String raw = NativeCrashTrace.parse(new ByteArrayInputStream(tombstone), 123, bad);
            assert raw.contains("#00 pc ") && raw.contains(args[1]) && raw.contains(args[2]);
            assert !raw.contains(" at ");
        }
    }
}
