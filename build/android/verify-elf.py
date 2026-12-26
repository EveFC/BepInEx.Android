"""Check ARM64 Android shared objects for 16 KiB load and RELRO layout."""
import argparse
import struct
from pathlib import Path

PAGE = 16384
PT_LOAD = 1
PT_GNU_RELRO = 0x6474E552


def check(path):
    with path.open("rb") as file:
        header = file.read(64)
        if header[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<HH", header, 16) != (3, 183):
            raise ValueError("expected a little-endian ARM64 ELF shared library")

        file.seek(struct.unpack_from("<Q", header, 32)[0])
        entry_size, count = struct.unpack_from("<HH", header, 54)
        if entry_size != 56:
            raise ValueError("unexpected program header size")
        entries = [struct.unpack("<II6Q", file.read(entry_size)) for _ in range(count)]

    # See Android's bionic/linker/linker_phdr_16kib_compat.cpp, FixMinAlignFor16KiB.
    # p_align alone misses adjacent loads sharing a page and a partial RELRO prefix.
    loads = [ph for ph in entries if ph[0] == PT_LOAD]
    if not loads:
        raise ValueError("no load segments")

    previous_end = 0
    for _, _, offset, addr, _, _, size, alignment in loads:
        if alignment < PAGE or alignment & (alignment - 1):
            raise ValueError(f"invalid load alignment {alignment} at {addr:#x}")
        if (addr - offset) % PAGE:
            raise ValueError(f"incongruent file and virtual offsets at {addr:#x}")
        if previous_end > addr - addr % PAGE:
            raise ValueError(f"load at {addr:#x} shares a page with the preceding segment")
        previous_end = addr + size

        for relro in entries:
            if relro[0] == PT_GNU_RELRO and relro[3] == addr and relro[6] < size:
                end = addr + relro[6]
                if end % PAGE:
                    raise ValueError(f"RELRO prefix ends within a page at {end:#x}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("libraries", type=Path, nargs="+")
    failures = 0
    for library in parser.parse_args().libraries:
        try:
            check(library)
            print(f"{library} passed")
        except (OSError, ValueError, struct.error) as error:
            print(f"{library} failed ({error})")
            failures += 1
    raise SystemExit(1 if failures else 0)
