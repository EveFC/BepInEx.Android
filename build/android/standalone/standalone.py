"""Generate game-specific IL2CPP interop or build an aligned, unsigned ARM64 APK."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
from urllib.request import Request, urlopen
from zipfile import BadZipFile, ZipFile, ZipInfo, ZIP_DEFLATED

from bundle import (HERE, INDEX, MANIFEST, RUNTIME, SIGNATURE, executable, publish_file, rewrite_manifest,
                    run, runtime_index, validate_path)

ARM64 = "lib/arm64-v8a/"
IL2CPP = ARM64 + "libil2cpp.so"
MANAGERS = "assets/bin/Data/globalgamemanagers"
METADATA = "assets/bin/Data/Managed/Metadata/global-metadata.dat"
PROPERTIES = "assets/standalone.properties"
DOTNET = "assets/bep-dotnet.zip"
SYMBOLS = "assets/bep-symbols/"
GENERATOR = ["dotnet", HERE / "generator/Generator.dll"]
RUNTIME_ZIP = "BepInEx.Android.zip"
LAUNCHER_ZIP = "BepInEx.Android.Launcher-arm64.zip"
REFERENCES = {
    "2021.3.25": "0f72008cb0cbf6897c6ebb559eb2c244b90926e996b0fff3c2984c420f6ee084",
    "6000.0.76": "2ba752c2ca15cdbf780b123a3f335b745f1de14a15c3967211e1e58bed0fcfa5",
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def inspect_game(apk):
    names = apk.namelist()
    if len(names) != len(set(names)):
        raise ValueError("Duplicate APK entries")
    if any(n.startswith(("assets/bep-", ARM64 + "libnextbep")) or n == PROPERTIES
           or re.search(r"^lib/[^/]+/lib(?:frida|gadget|florida)", n, re.I) for n in names):
        raise ValueError("Use the original APK, without a launcher or Frida")
    for name in (MANIFEST, "classes.dex", "resources.arsc", ARM64 + "libmain.so", ARM64 + "libunity.so",
                 IL2CPP, MANAGERS, METADATA):
        if name not in names or not apk.getinfo(name).file_size:
            raise ValueError("Missing or empty APK entry: " + name)

    with apk.open(MANAGERS) as stream:
        header = stream.read(96)
    # The extended Unity serialized-file header (format 22+) occupies 48 bytes.
    offset = 48 if int.from_bytes(header[8:12], "big") >= 22 else 20
    match = re.match(rb"(\d+\.\d+\.\d+)[abcfp]\d+\x00", header[offset:])
    if not match:
        raise ValueError("Cannot determine the Unity version from globalgamemanagers")
    return match[0][:-1].decode("ascii")


def unity_libraries(unity, archive, work):
    version = re.match(r"\d+\.\d+\.\d+", unity)[0]
    if archive is None:
        url = f"https://unity.bepinex.dev/libraries/{version}.zip"
        print(f"Downloading {url}", flush=True)
        archive = work / "unity.zip"
        request = Request(url, headers={"User-Agent": "BepInEx.Android/6.0"})
        with urlopen(request, timeout=90) as source, archive.open("wb") as dest:
            shutil.copyfileobj(source, dest)
    if version in REFERENCES and digest(archive) != REFERENCES[version]:
        raise ValueError(f"Unity reference ZIP does not match {version}")

    refs = work / "references"
    refs.mkdir()
    with ZipFile(archive) as z:
        for name in z.namelist():
            if name.endswith(".dll"):
                if not re.fullmatch(r"[\w.+-]+\.dll", name, re.ASCII):
                    raise ValueError("Expected a flat Unity reference ZIP")
                with (refs / name).open("xb") as dest:
                    dest.write(z.read(name))
    if not (refs / "UnityEngine.CoreModule.dll").is_file():
        raise ValueError("Missing UnityEngine.CoreModule.dll in Unity reference ZIP")
    return refs


def generate(apk, info, archive, work, output):
    refs = unity_libraries(info["unity"], archive, work)
    library = apk.extract(IL2CPP, work)
    metadata = apk.extract(METADATA, work)
    assemblies = work / "interop"
    run(*GENERATOR, "generate", library, metadata, info["unity"], refs, assemblies)

    with ZipFile(output, "x", ZIP_DEFLATED, compresslevel=2) as cache:
        cache.writestr("inputs.json", json.dumps(info))
        for file in sorted(assemblies.glob("*.dll")):
            cache.write(file, file.name)


def reserve_pool(data):
    """Reserve the launcher's 1 MiB pool in the last writable segment on both page sizes."""
    if (len(data) < 64 or data[:6] != b"\x7fELF\x02\x01"
            or struct.unpack_from("<HH", data, 16) != (3, 183)):
        raise ValueError("Expected an ARM64 ELF shared library")

    table, = struct.unpack_from("<Q", data, 32)
    size, count = struct.unpack_from("<HH", data, 54)
    if size != 56 or table < 64 or table + size * count > len(data):
        raise ValueError("Invalid ELF program headers")
    loads = []
    for pos in range(table, table + count * size, size):
        kind, flags, offset, addr, _, filesz, memsz, _ = struct.unpack_from("<II6Q", data, pos)
        if kind == 1:
            if filesz > memsz or offset + filesz > len(data):
                raise ValueError("Invalid ELF load segment")
            loads.append((addr + memsz, pos, addr, flags))
    if not loads:
        raise ValueError("Missing ELF load segments")

    end, pos, addr, flags = max(loads, key=lambda item: item[0])
    pool_end = ((end + 16383) & ~16383) + 1024 * 1024
    if not flags & 2 or pool_end >= 1 << 64:
        raise ValueError("Expected a writable final ELF load segment")
    struct.pack_into("<Q", data, pos + 40, pool_end - addr)


def payload(runtime, cache, info, plugins, output):
    seen = set()

    def add(name, data):
        validate_path(name)
        if name.lower() in seen or not data:
            raise ValueError("Duplicate or empty payload file: " + name)
        seen.add(name.lower())
        # Stable timestamps keep the extraction ID independent of the packaging date.
        out.writestr(ZipInfo("BepInEx/" + name), data, compress_type=ZIP_DEFLATED, compresslevel=2)

    with ZipFile(output, "x") as out, ZipFile(runtime) as base, ZipFile(cache) as interop:
        if interop.namelist().count("inputs.json") != 1 or json.loads(interop.read("inputs.json")) != info:
            raise ValueError("Interop cache does not match this APK, runtime and generator")
        for name in ("Assembly-CSharp.dll", "UnityEngine.CoreModule.dll"):
            if name not in interop.namelist():
                raise ValueError("Missing interop assembly: " + name)

        for name in sorted(base.namelist()):
            if name.endswith(("/", "/.keep")):
                continue
            if not name.startswith(("core/", "config/")):
                raise ValueError("Unexpected runtime entry: " + name)
            data = base.read(name)
            if name == "config/BepInEx.cfg":
                data = data.replace(b"DumpDummyAssemblies = true", b"DumpDummyAssemblies = false")
            add(name, data)

        for name in sorted(interop.namelist()):
            if name == "inputs.json":
                continue
            if "/" in name or not name.endswith(".dll"):
                raise ValueError("Unexpected interop entry: " + name)
            add("interop/" + name, interop.read(name))

        for plugin in plugins:
            if plugin.suffix.lower() == ".dll":
                add("plugins/" + plugin.name, plugin.read_bytes())
                continue
            with ZipFile(plugin) as files:
                for name in sorted(files.namelist()):
                    if name.endswith("/"):
                        continue
                    if not name.startswith("BepInEx/plugins/"):
                        raise ValueError("Plugin ZIP must contain only BepInEx/plugins/: " + name)
                    add(name.removeprefix("BepInEx/"), files.read(name))


def next_dex(apk):
    dexes = {n for n in apk.namelist() if re.fullmatch(r"classes\d*\.dex", n)}
    if dexes != {"classes.dex"} | {f"classes{i}.dex" for i in range(2, len(dexes) + 1)}:
        raise ValueError("Game DEX files must be contiguous")
    return f"classes{len(dexes) + 1}.dex"


def package(apk, info, runtime, launcher, cache, plugins, tools, work, output, version=None):
    payload_path = work / "runtime.zip"
    payload(runtime, cache, info, plugins, payload_path)
    dex = next_dex(apk)
    editor = HERE / "editor"
    cp = os.pathsep.join([str(editor), str(editor / "*")])
    manifest = rewrite_manifest(apk, work, tools, cp)

    lib = work / "installed.so"
    image = bytearray(apk.read(IL2CPP))
    reserve_pool(image)
    lib.write_bytes(image)
    del image
    assembly_hash = subprocess.check_output([*GENERATOR, "hash", lib]).strip()
    if not re.fullmatch(rb"[a-f0-9]{16}", assembly_hash):
        raise ValueError("Invalid interop hash")

    stamp = hashlib.sha256("".join((info["apk"], digest(launcher), digest(payload_path),
                                    digest(lib), info["unity"])).encode()).hexdigest()
    raw = work / "unaligned.apk"
    with ZipFile(launcher) as boot, ZipFile(raw, "x", compresslevel=2) as out:
        for entry in apk.infolist():
            name = entry.filename
            if SIGNATURE.fullmatch(name) or name in (ARM64 + "libmain.so", MANIFEST):
                continue
            if name.startswith("lib/") and not name.startswith(ARM64):
                continue
            if name == IL2CPP:
                out.write(lib, name, compress_type=entry.compress_type)
            else:
                out.writestr(name, apk.read(entry), compress_type=entry.compress_type)

        out.writestr(MANIFEST, manifest, compress_type=apk.getinfo(MANIFEST).compress_type)
        out.writestr(dex, boot.read("classes.dex"), compress_type=ZIP_DEFLATED)
        for name in boot.namelist():
            if name.startswith(ARM64):
                if name in out.namelist():
                    raise ValueError("Conflicting launcher library: " + name)
                out.writestr(name, boot.read(name))
            elif name.startswith(SYMBOLS) and name.endswith(".so.map"):
                out.writestr(name, boot.read(name), compress_type=ZIP_DEFLATED, compresslevel=9)
        out.writestr(DOTNET, boot.read(DOTNET))
        out.write(payload_path, RUNTIME)
        properties = f"unity={info['unity']}\nid={stamp}\n"
        if version:
            properties += f"release={version}\n"
        out.writestr(PROPERTIES, properties)
        # Both page sizes load exactly the same padded image.
        for page in (4096, 16384):
            out.writestr(f"assets/bep-hash-{page}", assembly_hash)

    # Reopen so zipfile reads the normalized on-disk paths on Windows.
    with ZipFile(raw, "a") as out:
        out.writestr(INDEX, runtime_index(out), compress_type=ZIP_DEFLATED)

    align = executable(tools, "zipalign")
    run(align, "-P", "16", "4", raw, output)
    run(align, "-c", "-P", "16", "4", output)
    with ZipFile(output) as check:
        if check.testzip() or check.read(INDEX) != runtime_index(check):
            raise ValueError("APK integrity check failed")
    print(f"Verified unsigned ARM64 APK with {dex}, interop hash {assembly_hash.decode()}.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("apk", type=Path, help="Original Unity IL2CPP APK")
    common.add_argument("output", type=Path, help="New output file")
    common.add_argument("--unity-libs", type=Path, help="Use the matching Unity reference ZIP offline")
    commands.add_parser("generate", parents=[common], help="Create a reusable interop ZIP")
    pack = commands.add_parser("pack", parents=[common], help="Create an unsigned APK")
    pack.add_argument("--interop", type=Path, help="Reuse a ZIP created by generate")
    pack.add_argument("--plugin", type=Path, action="append", default=[], help="DLL or plugin ZIP, repeatable")
    pack.add_argument("--sdk", type=Path, default=os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT"))
    pack.add_argument("--build-tools", default="35.0.1")
    pack.add_argument("--assets", type=Path, default=HERE, help="Directory containing runtime and launcher ZIPs")
    args = parser.parse_args()
    if args.output.exists():
        parser.error(f"Output already exists: {args.output}")
    if args.command == "pack":
        if not args.sdk:
            parser.error("Set ANDROID_HOME or pass --sdk")
        if args.interop and args.unity_libs:
            parser.error("--interop and --unity-libs are mutually exclusive")

    release = json.loads((HERE / "release.json").read_text())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as tmp, ZipFile(args.apk) as apk:
        work = Path(tmp)
        info = {"unity": inspect_game(apk), "apk": digest(args.apk),
                "runtime": release[RUNTIME_ZIP], "generator": digest(GENERATOR[1])}
        print(f"Unity {info['unity']}, APK SHA-256 {info['apk']}", flush=True)
        result = work / "result"
        if args.command == "generate":
            generate(apk, info, args.unity_libs, work, result)
        else:
            runtime = args.assets / RUNTIME_ZIP
            launcher = args.assets / LAUNCHER_ZIP
            for path in (runtime, launcher):
                if digest(path) != release[path.name]:
                    raise ValueError(f"{path.name} does not match this tools release")
            cache = args.interop or work / "interop.zip"
            if not args.interop:
                generate(apk, info, args.unity_libs, work, cache)
            package(apk, info, runtime, launcher, cache, args.plugin,
                    args.sdk / "build-tools" / args.build_tools, work, result, release.get("version"))

        publish_file(result, args.output)
        print(f"Created {args.output}")


if __name__ == "__main__":
    try:
        main()
    except (BadZipFile, KeyError, OSError, ValueError, subprocess.CalledProcessError) as error:
        raise SystemExit(f"Standalone build failed: {error}") from error
