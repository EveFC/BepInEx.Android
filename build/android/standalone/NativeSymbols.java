package com.bepinex.android.tools;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Lazily load maps only for libraries on the crashing thread. Discard them after formatting. */
final class NativeSymbols {
    private final Payload.Assets assets;
    private final Map<String, Library> libraries = new HashMap<>();

    NativeSymbols(Payload.Assets assets) {
        this.assets = assets;
    }

    private Library load(String file) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                assets.open("bep-symbols/" + file + ".map")))) {
            return new Library(in);
        } catch (IOException | RuntimeException ignored) {
            // A legacy APK, a game library or an unreadable map must not hide the native trace.
            return null;
        }
    }

    String describe(String file, String buildId, long pc, String function, long offset) {
        String location = "";
        if (pc >= 0 && pc < Integer.MAX_VALUE && buildId.length() == 40 &&
                file.matches("lib[a-zA-Z0-9_]+\\.so")) {
            if (!libraries.containsKey(file)) libraries.put(file, load(file));
            Library lib = libraries.get(file);
            // The APK may have been updated after the crash. Never guess from a filename alone.
            if (lib != null && lib.id.equalsIgnoreCase(buildId)) {
                int symbol = lib.functions.find((int) pc);
                if (symbol >= 0) {
                    function = lib.names[lib.functions.rows[symbol + 2]];
                    offset = pc - lib.functions.rows[symbol];
                }
                int line = lib.lines.find((int) pc);
                if (line >= 0)
                    location = " at " + lib.names[lib.lines.rows[line + 2]] + ":" + lib.lines.rows[line + 3];
            }
        }
        return (function.isEmpty() ? "" : " (" + function + "+" + offset + ")") + location;
    }

    // See native_symbols.py. Each map contains the ELF build ID, pooled names and
    // two sorted tables of non-overlapping [start, end) ranges keyed by relative PC.
    private static final class Library {
        final String id;
        final String[] names;
        final Ranges functions, lines;

        Library(DataInputStream in) throws IOException {
            if (in.readInt() != 0x42505331) throw new IOException("Unknown symbol map version");
            byte[] identity = new byte[40];
            in.readFully(identity);
            id = new String(identity, StandardCharsets.US_ASCII);
            int count = in.readInt();
            if (count <= 0 || count > 65536) throw new IOException("Invalid symbol count");
            names = new String[count];
            byte[] buf = new byte[384];
            for (int i = 0; i < count; i++) {
                int length = in.readUnsignedShort();
                if (length == 0 || length > buf.length) throw new IOException("Invalid symbol length");
                in.readFully(buf, 0, length);
                names[i] = new String(buf, 0, length, StandardCharsets.UTF_8);
            }
            functions = new Ranges(in, count);
            lines = new Ranges(in, count);
            if (in.read() != -1) throw new IOException("Trailing symbol map data");
        }
    }

    private static final class Ranges {
        final int[] rows;

        Ranges(DataInputStream in, int names) throws IOException {
            int count = in.readInt();
            if (count <= 0 || count > 500000) throw new IOException("Invalid range count");
            rows = new int[count * 4];
            int end = 0, index = 0, line = 0;
            for (int i = 0; i < rows.length; i += 4) {
                int start = Math.addExact(end, in.readInt());
                int next = Math.addExact(start, in.readInt());
                index = Math.addExact(index, in.readInt());
                line = Math.addExact(line, in.readInt());
                if (start < end || next <= start || index < 0 || index >= names || line < 0)
                    throw new IOException("Invalid symbol range");
                rows[i] = start;
                rows[i + 1] = next;
                rows[i + 2] = index;
                rows[i + 3] = line;
                end = next;
            }
        }

        int find(int pc) {
            int low = 0, high = rows.length / 4;
            while (low < high) {
                int mid = (low + high) / 2;
                int i = mid * 4;
                if (pc < rows[i]) high = mid;
                else if (pc >= rows[i + 1]) low = mid + 1;
                else return i;
            }
            return -1;
        }
    }
}
