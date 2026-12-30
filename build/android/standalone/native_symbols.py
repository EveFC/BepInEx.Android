"""Build the launcher's offline maps from the exact ELF debug companions being published."""
import os
import re
import struct
import subprocess
import sys


def tool(ndk, name):
    host = {"win32": "windows", "linux": "linux", "darwin": "darwin"}[sys.platform]
    binary = "llvm-" + name + (".exe" if os.name == "nt" else "")
    return ndk / "toolchains/llvm/prebuilt" / (host + "-x86_64") / "bin" / binary


def build_id(ndk, path, *, debug):
    # Debug-only ELFs have an empty dynamic table. readelf can mention this on stderr.
    info = subprocess.check_output([tool(ndk, "readelf"), "-SW", "-n", path],
                                   stderr=subprocess.STDOUT, text=True)
    match = re.search(r"Build ID: ([0-9a-f]{40})\b", info)
    if not match:
        raise ValueError(f"Missing SHA-1 build ID in {path}")
    sections = set(re.findall(r"\[\s*\d+\]\s+(\.\S+)", info))
    if debug:
        if not {".debug_info", ".debug_line", ".symtab"} <= sections:
            raise ValueError(f"Missing native symbols in {path}")
    elif ".symtab" in sections or any(s.startswith(".debug_") for s in sections):
        raise ValueError(f"Unstripped launcher library: {path}")
    return match[1]


def functions(ndk, debug):
    output = subprocess.check_output([tool(ndk, "nm"), "--defined-only", "--numeric-sort",
                                      "--print-size", "--demangle", debug], encoding="utf-8")
    end = 0
    for match in re.finditer(r"^([0-9a-f]+) ([0-9a-f]+) [tTwW] (.+)$", output, re.M):
        start, size = int(match[1], 16), int(match[2], 16)
        # Aliases can share an address. Never extend a function into padding or the next function.
        if not size or start < end:
            continue
        end = start + size
        yield start, end, match[3], 0


def source_lines(ndk, debug):
    # An inline call can end in the middle of a DWARF line range. Resolve each
    # four-byte ARM64 instruction in batches and coalesce only identical locations.
    sections = subprocess.check_output([tool(ndk, "objdump"), "-h", debug], encoding="utf-8")
    text = re.search(r"\s\.text\s+([0-9a-f]+)\s+([0-9a-f]+)\s+TEXT", sections)
    if not text:
        raise ValueError(f"Missing .text in {debug}")
    size, base = (int(value, 16) for value in text.groups())
    command = [tool(ndk, "symbolizer"), "--obj", debug, "--functions=none", "--inlines", "--basenames"]
    batch = 128 * 1024
    previous = None
    for start in range(base, base + size, batch):
        pcs = range(start, min(start + batch, base + size), 4)
        locations = subprocess.check_output(command, input="".join(f"{pc:#x}\n" for pc in pcs),
                                            encoding="utf-8")
        for pc, stack in zip(pcs, locations.strip().split("\n\n"), strict=True):
            # The outermost inline location corresponds to the physical function from nm.
            file, line, _ = stack.splitlines()[-1].rsplit(":", 2)
            line = int(line)
            if file == "??" or not line:
                continue
            if previous and previous[1] == pc and previous[2:] == (file, line):
                previous = previous[0], pc + 4, file, line
            else:
                if previous:
                    yield previous
                previous = pc, pc + 4, file, line
    if previous:
        yield previous


def make_map(ndk, library, debug):
    identity = build_id(ndk, library, debug=False)
    if identity != build_id(ndk, debug, debug=True):
        raise ValueError(f"Debug companion does not match {library.name}")

    # NativeSymbols.java reads two delta-encoded tables and a shared string pool.
    # Repeated deltas, sizes and indices compress well in the APK's deflated asset.
    pool = {}
    tables = bytearray()
    for rows in (functions(ndk, debug), source_lines(ndk, debug)):
        table = bytearray()
        last = last_index = last_line = 0
        for start, end, name, line in rows:
            index = pool.setdefault(name, len(pool))
            table.extend(struct.pack(">IIii", start - last, end - start, index - last_index, line - last_line))
            last, last_index, last_line = end, index, line
        count = len(table) // 16
        if not 0 < count <= 500000 or last > 0x7fffffff:
            raise ValueError(f"Unsupported map ranges for {library.name}")
        tables.extend(struct.pack(">I", count))
        tables.extend(table)

    if len(pool) > 65536:
        raise ValueError(f"Too many map strings for {library.name}")
    data = bytearray(b"BPS1" + identity.encode("ascii") + struct.pack(">I", len(pool)))
    for name in pool:
        value = name.encode("utf-8")
        if len(value) > 384:
            value = value[:381].decode("utf-8", errors="ignore").encode("utf-8") + b"..."
        data.extend(struct.pack(">H", len(value)))
        data.extend(value)
    print(f"Mapped {library.name} ({identity})")
    return data + tables
