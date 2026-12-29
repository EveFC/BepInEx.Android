"""Exercise the extracted release on a synthetic APK without game assets or signing keys."""
import argparse
import io
from pathlib import Path
import subprocess
import sys
import tempfile
from zipfile import ZipFile

import standalone as cli
from test_standalone import sample_cache, sample_game

MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.example.fixture">
  <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34"/>
  <application android:extractNativeLibs="true">
    <activity android:name="com.unity3d.player.UnityPlayerActivity" android:exported="true">
      <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
      </intent-filter>
    </activity>
  </application>
</manifest>"""


def verify(args, work):
    tools = args.sdk / "build-tools" / args.build_tools
    aapt = cli.executable(tools, "aapt2")
    game = work / "original.apk"
    built = work / "unsigned.apk"
    cache = work / "interop.zip"
    unity = "6000.0.76f1"
    (work / cli.MANIFEST).write_text(MANIFEST)
    cli.run(aapt, "link", "-I", args.sdk / "platforms/android-34/android.jar",
            "--manifest", work / cli.MANIFEST, "-o", game)
    with ZipFile(game, "a") as z:
        sample_game(z, unity)
        z.writestr("META-INF/EXAMPLE.RSA", b"old")
        z.writestr("lib/armeabi-v7a/libmain.so", b"old")
    plugin = work / "Fixture.dll"
    plugin.write_bytes(b"test plugin")

    runtime = args.dist / cli.RUNTIME_ZIP
    with ZipFile(args.dist / "BepInEx.Android.Tools.zip") as z, ZipFile(runtime) as managed:
        for name in managed.namelist():
            if name.startswith("core/") and name.endswith(".dll"):
                if z.read("generator/" + Path(name).name) != managed.read(name):
                    raise ValueError("Generator dependency differs from runtime: " + name)
        z.extractall(work)

    # Stub the per-game Cpp2IL output. The real generator still computes the installed-image hash.
    sample_cache(cache, {"apk": cli.digest(game), "unity": unity, "runtime": cli.digest(runtime),
                         "generator": cli.digest(work / "generator/Generator.dll")})
    cli.run(sys.executable, work / "standalone.py", "pack", game, built, "--sdk", args.sdk,
            "--build-tools", args.build_tools, "--assets", args.dist, "--interop", cache, "--plugin", plugin)

    badging = subprocess.check_output([aapt, "dump", "badging", built])
    if (b"package: name='org.example.fixture'" not in badging
            or b"launchable-activity: name='com.bepinex.android.tools.StorageActivity'" not in badging):
        raise ValueError("Incorrect launcher manifest")
    with ZipFile(built) as apk:
        if "META-INF/EXAMPLE.RSA" in apk.namelist() or any(n.startswith("lib/armeabi") for n in apk.namelist()):
            raise ValueError("Unexpected signature or non-ARM64 library")
        if apk.read("assets/bep-hash-4096") != apk.read("assets/bep-hash-16384"):
            raise ValueError("Both Android page sizes must use the installed-image hash")
        if not apk.read("classes3.dex").startswith(b"dex\n") or apk.read("classes2.dex") != b"fixture":
            raise ValueError("Launcher DEX was not appended correctly")
        for name in ("libmain", "libnextbep", "libcoreclr", "libdobby", "libcrypto", "libssl"):
            apk.getinfo(cli.ARM64 + name + ".so")
        with ZipFile(io.BytesIO(apk.read(cli.DOTNET))) as dotnet:
            dotnet.getinfo("System.Private.CoreLib.dll")
        with ZipFile(io.BytesIO(apk.read(cli.RUNTIME))) as payload:
            payload.getinfo("BepInEx/interop/Assembly-CSharp.dll")
            payload.getinfo("BepInEx/core/BepInEx.Unity.IL2CPP.dll")
            if payload.read("BepInEx/plugins/Fixture.dll") != plugin.read_bytes():
                raise ValueError("Plugin was not packaged")
    cli.run("javac", "--release", "17", "-d", work,
            cli.HERE / "Payload.java", cli.HERE / "tests/PayloadTest.java")
    cli.run("java", "-ea", "-cp", work, "com.bepinex.android.tools.PayloadTest", built, work / "storage")
    print("Standalone release smoke test passed.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", type=Path, default=cli.HERE.parents[2] / "bin")
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--build-tools", default="35.0.1")
    with tempfile.TemporaryDirectory() as tmp:
        verify(parser.parse_args(), Path(tmp))
