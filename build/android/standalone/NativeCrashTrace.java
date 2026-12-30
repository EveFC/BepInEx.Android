package com.bepinex.android.tools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;

/** Extract only the faulting thread using AOSP system/core/debuggerd/proto/tombstone.proto. */
final class NativeCrashTrace {
    private static final int MAX_INPUT = 8 * 1024 * 1024;
    private static final int MAX_FRAMES = 64;
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}\\p{Zl}\\p{Zp}]");

    static String parse(InputStream in, int expectedPid, Payload.Assets assets) throws IOException {
        Proto tombstone = read(in);
        if (tombstone.number(5) != expectedPid) return null;
        long tid = tombstone.number(6);
        if (tid == 0) return null;

        Proto signal = tombstone.message(10);
        // Tombstone.threads is a map from tid to Thread. Never fall back to an unrelated thread.
        for (Proto entry = tombstone.message(16); entry != null; entry = tombstone.nextMessage(16)) {
            if (entry.number(1) != tid) continue;
            Proto thread = entry.message(2);
            if (thread == null) return null;
            long id = thread.number(1);
            if (id != 0 && id != tid) return null;
            return format(signal, tid, thread, new NativeSymbols(assets));
        }
        return null;
    }

    private static Proto read(InputStream in) throws IOException {
        // The threads map can precede the faulting tid. Keep bounded slices for a second pass.
        byte[] data = new byte[65536];
        int size = 0;
        while (true) {
            if (size == data.length) {
                if (size == MAX_INPUT) {
                    if (in.read() != -1) throw new IOException("Oversized tombstone");
                    break;
                }
                data = Arrays.copyOf(data, size * 2);
            }
            int n = in.read(data, size, data.length - size);
            if (n < 0) break;
            if (n == 0) throw new IOException("Empty tombstone read");
            size += n;
        }
        return new Proto(data, 0, size);
    }

    private static String format(Proto signal, long tid, Proto thread, NativeSymbols symbols) throws IOException {
        StringBuilder out = new StringBuilder();
        if (signal != null) {
            String name = signal.text(2, 32);
            String code = signal.text(4, 64);
            out.append("Signal: ").append(signal.number(1));
            if (!name.isEmpty()) out.append(" (").append(name).append(')');
            out.append(", code ").append((int) signal.number(3));
            if (!code.isEmpty()) out.append(" (").append(code).append(')');
            if (signal.number(8) != 0)
                out.append(", fault addr 0x").append(Long.toHexString(signal.number(9)));
            out.append('\n');
        }

        String name = thread.text(2, 64);
        out.append("Native backtrace (tid ").append(tid);
        if (!name.isEmpty()) out.append(", ").append(name);
        out.append("):\n");

        int count = 0;
        for (Proto frame = thread.message(4); frame != null; frame = thread.nextMessage(4)) {
            // Stay within CrashReport's 64 KiB per-record limit even with multibyte symbols.
            if (count == MAX_FRAMES || out.length() >= 20000) {
                out.append("[backtrace truncated]\n");
                break;
            }
            String file = frame.text(6, 4096);
            file = file.substring(file.lastIndexOf('/') + 1);
            String function = frame.text(4, 384);
            String buildId = frame.text(8, 128);

            // rel_pc is relative to the ELF image, unlike the process address in pc.
            long pc = frame.number(1);
            out.append(String.format(Locale.ROOT, "  #%02d pc %016x  %s", count++, pc,
                file.isEmpty() || file.length() > 256 ? "<unknown>" : file));
            out.append(symbols.describe(file, buildId, pc, function, frame.number(5)));
            if (!buildId.isEmpty()) out.append(" (BuildId: ").append(buildId).append(')');
            out.append('\n');
        }
        return count == 0 ? null : out.toString();
    }

    // The injected launcher cannot assume a compatible protobuf runtime in the game APK.
    // Each cursor is confined to one message. Skip unknown fields without decoding their contents.
    private static final class Proto {
        private final byte[] data;
        private final int start, end;
        private int pos;

        Proto(byte[] data, int start, int end) {
            this.data = data;
            this.start = start;
            this.end = end;
        }

        long number(int field) throws IOException {
            pos = start;
            return find(field, 0) ? varint() : 0;
        }

        String text(int field, int limit) throws IOException {
            Proto value = message(field);
            if (value == null || value.end - value.start > limit) return "";
            String text = new String(data, value.start, value.end - value.start, StandardCharsets.UTF_8);
            return CONTROL.matcher(text).replaceAll(" ");
        }

        Proto message(int field) throws IOException {
            pos = start;
            return nextMessage(field);
        }

        Proto nextMessage(int field) throws IOException {
            if (!find(field, 2)) return null;
            long length = varint();
            int offset = pos;
            skip(length);
            return new Proto(data, offset, pos);
        }

        private boolean find(int field, int wire) throws IOException {
            while (pos < end) {
                long tag = varint();
                if (tag < 8 || tag > 0xffffffffL) throw new IOException("Invalid protobuf tag");
                if (tag == ((field << 3) | wire)) return true;
                switch ((int) (tag & 7)) {
                    case 0: varint(); break;
                    case 1: skip(8); break;
                    case 2: skip(varint()); break;
                    case 5: skip(4); break;
                    default: throw new IOException("Invalid protobuf wire type");
                }
            }
            return false;
        }

        private void skip(long length) throws IOException {
            if (length < 0 || length > end - pos) throw new IOException("Truncated protobuf field");
            pos += (int) length;
        }

        private long varint() throws IOException {
            long value = 0;
            for (int shift = 0; shift < 64 && pos < end; shift += 7) {
                int b = data[pos++] & 255;
                if (shift == 63 && b > 1) break;
                value |= (long) (b & 127) << shift;
                if (b < 128) return value;
            }
            throw new IOException("Invalid protobuf varint");
        }
    }
}
