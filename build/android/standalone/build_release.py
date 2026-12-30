"""Build the standalone ARM64 launcher and portable host tools beside the runtime ZIP."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from urllib.request import urlopen
from zipfile import ZipFile, ZIP_DEFLATED

from bundle import HERE, compile_dex, publish_file, run
from native_symbols import make_map, tool

ROOT = HERE.parents[2]
REVISION = "414c9de0c875b9ada0dcbf50f39ef770e3e7c7ce"
REPO = "NextBep/BepInEx.Android.Launcher"
DOTNET = "https://raw.githubusercontent.com/dotnet/runtime/v10.0.5"
REBUILT = ("libdobby.so", "libcrypto.so", "libssl.so")
LAUNCHER_LIBS = {"libmain.so": "main", "libnextbep.so": "nextbep"}


def fetch(cache, name, url, expected):
    path = cache / name
    if not path.exists():
        print(f"Fetching {url}", flush=True)
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            download = Path(tmp) / name
            with urlopen(url, timeout=90) as response, download.open("wb") as stream:
                shutil.copyfileobj(response, stream)
            if hashlib.sha256(download.read_bytes()).hexdigest() != expected:
                raise ValueError(f"Unexpected SHA-256 for {name}")
            publish_file(download, path, replace=True)
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f"Unexpected SHA-256 for {path}")
    return path


def build_launcher(args, work, output, symbols):
    archive = fetch(args.cache, f"launcher-{REVISION}.zip", f"https://codeload.github.com/{REPO}/zip/{REVISION}",
                    "01a03168b4d0caab0ade2aad90e649363c4b14bb59925e54e7fd3234e8d99524")
    prefix = f"BepInEx.Android.Launcher-{REVISION}/app/src/main/"
    with ZipFile(archive) as source:
        # Never copy the upstream application, signing files or bundled managed runtime.
        for name in source.namelist():
            path = name.removeprefix(prefix)
            if path.startswith(("cpp/", "jniLibs/arm64-v8a/")) and not name.endswith("/"):
                dest = work / path
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(source.read(name))
        dotnet = source.read(prefix + "assets/dotnet.zip")

    libs = work / "jniLibs/arm64-v8a"
    for name in REBUILT:
        shutil.copyfile(args.native / "arm64-v8a" / name, libs / name)

    # Keep git apply independent of any parent checkout.
    subprocess.run(["git", "apply", "--no-index", HERE / "launcher.patch"], cwd=work / "cpp",
                   env={**os.environ, "GIT_CEILING_DIRECTORIES": str(work)}, check=True)
    build = work / "native"
    run("cmake", "-S", work / "cpp", "-B", build, "-G", "Ninja",
        "-DCMAKE_TOOLCHAIN_FILE=" + (args.ndk / "build/cmake/android.toolchain.cmake").as_posix(),
        "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-28", "-DANDROID_STL=c++_static",
        "-DCMAKE_BUILD_TYPE=Release", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
    run("cmake", "--build", build, "--parallel", "4")

    companions = {name: args.native / "symbols/arm64-v8a" / (name + ".debug") for name in REBUILT}
    for name, folder in LAUNCHER_LIBS.items():
        source = build / folder / name
        companions[name] = work / (name + ".debug")
        run(tool(args.ndk, "objcopy"), "--only-keep-debug", source, companions[name])
        run(tool(args.ndk, "strip"), "--strip-unneeded", source, "-o", libs / name)

    files = sorted(libs.glob("*.so"))
    run(sys.executable, HERE.parent / "verify-elf.py", *files)
    dex = compile_dex(work, args.sdk / "build-tools" / args.build_tools, args.sdk / "platforms/android-34/android.jar")

    with ZipFile(output, "w", ZIP_DEFLATED) as out, ZipFile(symbols, "w", ZIP_DEFLATED) as debug_zip:
        out.writestr("classes.dex", dex)
        out.writestr("assets/bep-dotnet.zip", dotnet)
        for file in files:
            out.write(file, "lib/arm64-v8a/" + file.name)
            if file.name in companions:
                debug = companions[file.name]
                debug_zip.write(debug, "arm64-v8a/" + debug.name)
                out.writestr("assets/bep-symbols/" + file.name + ".map",
                             make_map(args.ndk, file, debug), compresslevel=9)

        out.writestr("NOTICE.txt", f"Standalone adaptation of https://github.com/{REPO}/tree/{REVISION}\n"
                     "Includes the launcher's .NET runtime and a modified native bootstrap (see launcher.patch).\n")
        out.write(HERE / "launcher.patch", "launcher.patch")
        out.write(args.native / "Dobby/LICENSE", "licenses/Dobby.txt")
        out.write(args.native / "openssl/LICENSE.txt", "licenses/OpenSSL.txt")
        out.write(fetch(args.cache, "dotnet-license.txt", DOTNET + "/LICENSE.TXT",
                        "cfc21f5e8bd655ae997eec916138b707b1d290b83272c02a95c9f821b8c87310"),
                  "licenses/dotnet.txt")
        out.write(fetch(args.cache, "dotnet-notices.txt", DOTNET + "/THIRD-PARTY-NOTICES.TXT",
                        "66f1d4e44973185519bb4aa8a9718eb22fc7af2cc532e3ae9cfc4c127ee7fc54"),
                  "licenses/dotnet-notices.txt")


def build_tools(args, work, runtime, launcher, output):
    core = work / "core"
    with ZipFile(runtime) as source:
        for name in source.namelist():
            if name.startswith("core/") and name.endswith(".dll"):
                source.extract(name, work)

    generator = work / "generator"
    run("dotnet", "build", HERE / "Generator/Generator.csproj", "-c", "Release",
        "-p:RuntimeCore=" + core.as_posix(), "-p:NuGetAudit=false", "--output", generator)
    editor = work / "editor"
    editor.mkdir()
    jars = [
        fetch(args.cache, "aapt2-proto.jar",
              "https://dl.google.com/dl/android/maven2/com/android/tools/build/aapt2-proto/"
              "8.7.3-12006047/aapt2-proto-8.7.3-12006047.jar",
              "b32f7d4b2975ac9ee7f06054c18f1fea9da045dc1a61ff436ecf543480036302"),
        fetch(args.cache, "protobuf-java.jar",
              "https://repo.maven.apache.org/maven2/com/google/protobuf/protobuf-java/3.25.5/protobuf-java-3.25.5.jar",
              "8540247fad9e06baefa8fb45eb313802d019f485f14300e0f9d6b556ed88e753")
    ]
    run("javac", "--release", "17", "-cp", os.pathsep.join(map(str, jars)), "-d", editor,
        HERE / "ManifestEditor.java")

    with ZipFile(output, "w", ZIP_DEFLATED) as out:
        for name in ("standalone.py", "bundle.py", "README.md"):
            out.write(HERE / name, name)
        for file in sorted(generator.iterdir()):
            if file.suffix in (".dll", ".json"):
                out.write(file, "generator/" + file.name)
        for file in [*jars, *editor.glob("*.class")]:
            out.write(file, "editor/" + file.name)

        out.write(ROOT / "LICENSE", "licenses/BepInEx.txt")
        with ZipFile(jars[0]) as jar:
            out.writestr("licenses/aapt2-NOTICE.txt", jar.read("NOTICE"))
        out.write(fetch(args.cache, "protobuf-license.txt",
                        "https://raw.githubusercontent.com/protocolbuffers/protobuf/v25.5/LICENSE",
                        "6e5e117324afd944dcf67f36cf329843bc1a92229a8cd9bb573d7a83130fea7d"),
                  "licenses/protobuf.txt")
        release = {file.name: hashlib.sha256(file.read_bytes()).hexdigest() for file in (runtime, launcher)}
        ref = os.getenv("GITHUB_REF") or os.getenv("GITEA_REF", "")
        if re.fullmatch(r"refs/tags/v[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?", ref):
            release["version"] = ref.removeprefix("refs/tags/")
        out.writestr("release.json", json.dumps(release, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--build-tools", default="35.0.1")
    parser.add_argument("--native", type=Path, default=ROOT / "bin/android-native")
    parser.add_argument("--cache", type=Path, default=ROOT / "bin/standalone-cache")
    parser.add_argument("--dist", type=Path, default=ROOT / "bin")
    args = parser.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    args.dist = args.dist.resolve()
    args.ndk = args.ndk.resolve()
    runtime = args.dist / "BepInEx.Android.zip"
    if not runtime.is_file():
        parser.error(f"Build or download {runtime} first")

    with tempfile.TemporaryDirectory(dir=args.dist) as tmp:
        work = Path(tmp)
        launcher = work / "BepInEx.Android.Launcher-arm64.zip"
        symbols = work / "BepInEx.Android.Symbols-arm64.zip"
        tools = work / "BepInEx.Android.Tools.zip"
        build_launcher(args, work, launcher, symbols)
        build_tools(args, work, runtime, launcher, tools)
        for archive in (launcher, tools, symbols):
            with ZipFile(archive) as z:
                if z.testzip() is not None:
                    raise ValueError(f"Invalid ZIP: {archive.name}")
            publish_file(archive, args.dist / archive.name, replace=True)
            print("Built", args.dist / archive.name)


if __name__ == "__main__":
    main()
