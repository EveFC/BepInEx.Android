"""Upgrade an existing private standalone APK to shared storage. Output is aligned and unsigned."""

import argparse
import base64
import hashlib
import io
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from zipfile import ZipFile, ZIP_DEFLATED


HERE = Path(__file__).resolve().parent
MANIFEST = "AndroidManifest.xml"
DEX = "classes3.dex"
RUNTIME = "assets/bep-runtime.zip"
INDEX = "assets/bep-files.properties"
SIGNATURE = re.compile(r"META-INF/[^/]+\.(SF|RSA|DSA|EC|MF)", re.I)


def executable(tools, name):
    return tools / (name + ".exe" if os.name == "nt" else name)


def run(*args):
    subprocess.run(args, check=True)


def publish_file(source, destination, *, replace=False):
    # On Windows a rename preserves the private ACL inherited from TemporaryDirectory.
    # A sibling file inherits the destination directory's access rules instead.
    if os.name != "nt":
        if replace:
            source.replace(destination)
        else:
            os.link(source, destination)
        return

    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as stream:
        pending = Path(stream.name)
    try:
        shutil.copyfile(source, pending)
        if replace:
            pending.replace(destination)
        else:
            pending.rename(destination)
    finally:
        pending.unlink(missing_ok=True)


def compile_launcher(apk, work, tools, android):
    # Only replace the isolated launcher dex. Fail if a new game build uses this slot.
    old = work / DEX
    old.write_bytes(apk.read(DEX))
    dump = subprocess.check_output([executable(tools, "dexdump"), old])
    names = re.findall(rb"Class descriptor\s*:\s*'L([^;]+);'", dump)
    expected = {b"com/bepinex/android/tools/FusionConfig", b"com/bepinex/android/tools/JniBridge"}
    if {name.split(b"$$")[0] for name in names} != expected:
        raise ValueError("Expected an isolated standalone launcher in " + DEX)

    return compile_dex(work, tools, android)


def compile_dex(work, tools, android):
    classes = work / "classes"
    dex = work / "dex"
    classes.mkdir()
    dex.mkdir()
    run("javac", "--release", "8", "-cp", android, "-d", classes,
        HERE / "FusionConfig.java", HERE / "StorageActivity.java", HERE / "Payload.java",
        HERE / "CrashReport.java", HERE / "NativeCrashTrace.java", HERE / "NativeSymbols.java",
        HERE / "ReportFormatter.java", HERE / "ReportProvider.java")
    run("java", "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8",
        "--lib", android, "--min-api", "28", "--output", dex, *sorted(classes.rglob("*.class")))
    return (dex / "classes.dex").read_bytes()


def edit_manifest(apk, work, tools, cache):
    def dependency(module):
        jars = list((cache / module).glob("*/*.jar"))
        if len(jars) != 1:
            raise ValueError("Expected a cached Gradle dependency at " + str(cache / module))
        return str(jars[0])

    cp = os.pathsep.join([str(work), dependency("com.android.tools.build/aapt2-proto/8.7.3-12006047"),
                          dependency("com.google.protobuf/protobuf-java/3.25.5")])
    run("javac", "-cp", cp, "-d", work, HERE / "ManifestEditor.java")
    return rewrite_manifest(apk, work, tools, cp)


def rewrite_manifest(apk, work, tools, cp):
    aapt = executable(tools, "aapt2")
    resources = work / "res.apk"
    proto = work / "proto.apk"
    edited = work / "edited.apk"
    binary = work / "binary.apk"
    original = work / "manifest.pb"
    patched = work / "patched.pb"

    with ZipFile(resources, "w") as out:
        for name in apk.namelist():
            if name in (MANIFEST, "resources.arsc") or name.startswith("res/"):
                out.writestr(name, apk.read(name))

    run(aapt, "convert", "--output-format", "proto", "-o", proto, resources)
    with ZipFile(proto) as source, ZipFile(edited, "w") as out:
        original.write_bytes(source.read(MANIFEST))
        run("java", "-cp", cp, "ManifestEditor", original, patched)
        for name in source.namelist():
            out.writestr(name, patched.read_bytes() if name == MANIFEST else source.read(name))

    run(aapt, "convert", "--output-format", "binary", "-o", binary, edited)
    with ZipFile(binary) as result:
        return result.read(MANIFEST)


def validate_path(name):
    if (not re.fullmatch(r"[\w./+-]+", name, re.ASCII)
            or any(part in ("", ".", "..") for part in name.split("/"))):
        raise ValueError("Invalid runtime path " + name)


def runtime_index(apk):
    lines = []
    seen = set()
    with ZipFile(io.BytesIO(apk.read(RUNTIME))) as payload:
        for entry in payload.infolist():
            if entry.is_dir():
                continue
            name = entry.filename.removeprefix("BepInEx/")
            validate_path(name)
            if name == entry.filename or name.lower() in seen:
                raise ValueError("Unexpected or duplicate runtime path " + entry.filename)
            seen.add(name.lower())
            digest = base64.b64encode(hashlib.sha256(payload.read(entry)).digest()).decode("ascii")
            lines.append(f"{name}={digest}\n")
    return "".join(sorted(lines)).encode("ascii")


def bundle(source, output, tools, android, cache):
    if output.exists():
        raise FileExistsError(output)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp, ZipFile(source) as apk:
        work = Path(tmp)
        index = runtime_index(apk)
        launcher = compile_launcher(apk, work, tools, android)
        manifest = edit_manifest(apk, work, tools, cache)
        unaligned = work / "unsigned.apk"
        with ZipFile(unaligned, "w") as out:
            for entry in apk.infolist():
                name = entry.filename
                if SIGNATURE.fullmatch(name) or name in (MANIFEST, DEX, INDEX):
                    continue
                out.writestr(name, apk.read(entry), compress_type=entry.compress_type)
            out.writestr(MANIFEST, manifest, compress_type=apk.getinfo(MANIFEST).compress_type)
            out.writestr(DEX, launcher, compress_type=apk.getinfo(DEX).compress_type)
            out.writestr(INDEX, index, compress_type=ZIP_DEFLATED)
        run(executable(tools, "zipalign"), "-P", "16", "4", unaligned, output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--build-tools", default="35.0.1")
    parser.add_argument("--platform", default="android-34")
    parser.add_argument("--gradle-cache", type=Path,
                        default=Path.home() / ".gradle/caches/modules-2/files-2.1")
    args = parser.parse_args()
    bundle(args.source, args.output, args.sdk / "build-tools" / args.build_tools,
           args.sdk / "platforms" / args.platform / "android.jar", args.gradle_cache)
