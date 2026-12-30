# Standalone Android tools

The same commands support IMYS and TSK. Start from the original, single APK
with ARM64 Unity IL2CPP, extracted native libraries and a standard
`UnityPlayerActivity` launcher. The output targets ARM64 Android 9 and newer.
Use the original APK again for each rebuild. Existing standalone or Frida
builds are rejected.

## Use a release

Download `BepInEx.Android.zip`, `BepInEx.Android.Launcher-arm64.zip`,
`BepInEx.Android.Tools.zip` and `SHA256SUMS.txt` from the same release.
The separate `BepInEx.Android.Symbols-arm64.zip` is optional for debugging.
Keep the runtime and launcher ZIPs intact. The tools check their SHA-256
digests against the release they were built with. In a new directory, run

```bash
sha256sum --ignore-missing -c SHA256SUMS.txt
python -m zipfile -e BepInEx.Android.Tools.zip .
python standalone.py --help
```

Use Python 3.11 or newer and the .NET 10 runtime for generation. Packaging
also needs Java 17+ and Android SDK Build Tools 35.0.1. Set `ANDROID_HOME`
or pass `--sdk PATH` and optionally `--build-tools VERSION`. Use
`--assets DIR` if both unopened ZIPs are outside the tools directory.
The host does not need the NDK, Gradle, Node.js or a game installation.

### IMYS

The Android plugin archive contains the updater, core and Android font under
`BepInEx/plugins/`. The following commands generate once and reuse the
result for each APK variant.

```bash
python standalone.py generate imys.apk imys-interop.zip
python standalone.py pack imys.apk imys-unsigned.apk --interop imys-interop.zip --plugin IMYSHook-1.2.0-Android.zip
```

### TSK

Omit `--interop` to generate fresh interop during packaging. An individual
DLL goes directly into `BepInEx/plugins/`. Repeat `--plugin` to add more
DLLs or ZIPs containing files under that directory. Omit the localization
archive if the updater should handle that download.

```bash
python standalone.py pack tsk.apk tsk-unsigned.apk --plugin TSKHook.Updater.dll --plugin TSKHook.dll --plugin TSKHook-Localization-Android-zh-TW.zip
```

Both commands detect Unity from `assets/bin/Data/globalgamemanagers` and
use the game's original ARM64 binary and metadata. Unity reference ZIPs
come from `https://unity.bepinex.dev/libraries/<major.minor.build>.zip`.
For offline generation pass `--unity-libs 6000.0.76.zip` (IMYS 3.6.50)
or `--unity-libs 2021.3.25.zip` (TSK 01.03.19). These two archives are
hash-pinned. For a new engine version verify the reference ZIP before use.
The interop cache is specific to the original APK, runtime and generator.
Keep it in a trusted build directory. Only generated DLLs enter the payload.

The packager appends a launcher DEX, keeps the game's ARM64 Unity library,
replaces the Unity entry library, and reserves 1 MiB after a 16 KiB boundary
in the final writable IL2CPP segment. Both page sizes use the hash of this
same installed image. The launcher extracts .NET, the prebuilt interop and
the indexed plugin files on first launch. The extraction ID changes with
the game, launcher or payload. Original game libraries may still require
page-size compatibility mode on 16 KiB devices.

### Sign the result

The CLI refuses to overwrite an existing output. It checks ZIP integrity,
the file index and 16 KiB ZIP alignment. Sign the resulting file separately
using the same application signing key as the previous distribution.
For example, with the Android Build Tools on PATH, run

```bash
apksigner sign --ks "$APK_KEYSTORE" --out signed.apk imys-unsigned.apk
apksigner verify --verbose --print-certs signed.apk
zipalign -c -P 16 4 signed.apk
```

## Build the release assets from source

From the repository root, first build the managed runtime as described in
the root README, or put its ZIP under `bin/`. Install the .NET 10 SDK,
Python 3.11+, Java 17+ JDK, Git, Android SDK platform 34, Build Tools
35.0.1, NDK 29.0.14206865, CMake, Ninja, Perl and GNU Make. Run in Bash

```bash
export ANDROID_NDK_ROOT="$ANDROID_HOME/ndk/29.0.14206865"
bash build/android/build-native.sh
python build/android/standalone/build_release.py --sdk "$ANDROID_HOME" --ndk "$ANDROID_NDK_ROOT"
python build/android/standalone/test_standalone.py
python build/android/standalone/verify_release.py --sdk "$ANDROID_HOME" --ndk "$ANDROID_NDK_ROOT"
```

The build applies `launcher.patch` to pinned [NextBep launcher sources](https://github.com/NextBep/BepInEx.Android.Launcher/tree/414c9de0c875b9ada0dcbf50f39ef770e3e7c7ce).
It compiles the standalone driver and DEX, uses the launcher's bundled .NET
runtime and substitutes rebuilt Dobby and OpenSSL libraries. The generator
compiles against the exact DLLs in the runtime ZIP. The release smoke test
uses a synthetic APK and placeholder interop to check packaging without game
downloads. It verifies the stripped libraries against their separate debug
files and compares offline report locations with LLVM. Test real interop
with the game commands above.

## Legacy private APK conversion

This packaging step takes an existing private standalone TSK APK. The input must
already include the native launcher, its isolated `classes3.dex`, runtime ZIPs,
Unity metadata, page-specific interop hashes and `standalone.properties`.
Use the source checkout for this older conversion path.

Use Python 3.9+, a JDK, Android SDK platform 34 and Build Tools 35.0.1. The host
manifest editor uses aapt2-proto 8.7.3-12006047 and protobuf-java 3.25.5 from
the Gradle cache. Run from the repository root with a new output file.

```powershell
python build/android/standalone/bundle.py private.apk shared-unsigned.apk --sdk $env:ANDROID_SDK_ROOT
apksigner sign --ks $env:TSK_KEYSTORE --out shared.apk shared-unsigned.apk
apksigner verify --print-certs shared.apk
```

## Crash reports

With **shared storage** enabled, the launcher automatically saves the latest
failure to `BepInEx_Android/<package>/BepInEx/BepInEx-report.txt` on the
primary shared volume. Open that folder in a file manager. If the game
closed suddenly, reopen it once so the launcher can finish the report.
No report button or file picker is needed. A new failure replaces the file.
Normal launches leave it in place. Other apps with storage access may read
this copy. Delete it when it is no longer needed.

With **private storage**, or if the shared folder cannot be written, open
the game from its icon. When prompted, tap **Share report** and choose who
should receive the file, or tap **Save** to select a folder such as Downloads.
Tap **Continue** to play without sending anything.

If there is no prompt, press and hold the game icon and choose **Crash report**
on home screens that support app shortcuts. The storage prompt also has a
**Crash report** button after the first game run. Use either option soon
after the problem, before opening the game repeatedly. Neither requires ADB,
All files access or reading log files.

### Information for support

The launcher keeps the current and preceding sessions in the app's private
no-backup directory. It exports only the affected session automatically.
The shortcut can export up to two sessions. The file
`BepInEx-report.txt` includes the game and device versions, Unity and build
information, storage mode, page size, startup milestones, selected native
loader messages, BepInEx and plugin errors, and available exception traces.
The managed listener writes immediately, independently of `LogOutput.log`.
The report excludes routine plugin and Unity output, configuration files
and system logs. Common credentials, email addresses and web URLs are
filtered on export. Error text can still contain personal information.
Share only with someone you trust. Nothing is uploaded automatically.

Start with **Crash Summary**. Each session has its own summary, game and
device information, BepInEx build and startup status, exception details,
native backtrace and available logs. Tagged builds include the release
version. The stage shows how far startup got or where an error was logged.
An incomplete startup or a plugin error alone does not prove the game
crashed. When Android reports a crash or an ANR, check the separate error
sections for earlier events in the same session.

**Loaded Plugins at Startup** lists the plugins that finished loading
when the chainloader completed. An error can identify a plugin by its
load record, its own logger or a stack frame in an assembly associated
with a single plugin. The plugin named in a report may be the caller
or the component that logged the error. Check the exception and stack
before attributing the failure.

For managed code, log the exception object so the stack is preserved.
Compile plugins with `<DebugType>embedded</DebugType>` to ship matching
Portable PDBs inside the DLL. The formatter shortens source paths to
file names and line numbers. Optimized code or missing symbols can leave
some frames without source locations.

On Android 11 and newer the launcher checks Android's recent process exit
history for a matching crash or unresponsive app. History can be missing.
On Android 9 and 10 an interrupted startup can also trigger the prompt if
the user closed the game early. Use manual export for in-game failures that
do not trigger the prompt.

On Android 12 and newer, reopening the game or using **Crash report** also
checks for the game's [native crash trace](https://developer.android.com/ndk/guides/debug#debug-tombstone).
The launcher extracts the signal, fault address when available, and up to
64 frames from the crashing thread. It discards the raw crash dump, including
other threads, registers and memory contents. If the trace is unavailable
or unreadable, the report still includes the recorded exit reason and logs.

Frame `#00` shows where the thread stopped. **First BepInEx** points to
the first launcher frame in `libmain.so` or `libnextbep.so` when present.
These locations can differ. Check callers for context. The APK
contains compressed maps for the five libraries built from source
(`libmain.so`, `libnextbep.so`, `libdobby.so`, `libcrypto.so` and `libssl.so`).
When the library name and ELF build ID match, the launcher looks up the
relative `pc` offline and adds the function, byte offset and source file
and line where available. No symbols download is needed on the phone.
If a map is missing or the build has changed, the report keeps Android's
frame information. Game, Unity, prebuilt .NET and system libraries need
their own symbols.

For inline call details, extract `BepInEx.Android.Symbols-arm64.zip` from
the same release on the same host that supplied the launcher. Compare the
debug file's build ID with the frame's `Build ID` before using the NDK tools.
For a `libnextbep.so` frame, replace `0x1234` with the frame's hexadecimal
relative `pc` including the `0x` prefix.

```bash
llvm-readelf -n arm64-v8a/libnextbep.so.debug
llvm-symbolizer --obj=arm64-v8a/libnextbep.so.debug --demangle --inlines 0x1234
```

Package a new APK with matching runtime, launcher and tools builds to add
this feature. Existing installations cannot report earlier crashes.

## Storage

Use the app icon or launch `com.bepinex.android.tools.StorageActivity` to see the storage
choice before Unity starts. Filter logcat by `NextBep` to see the actual root,
number of files installed and startup milestones.

| Device | Access for the shared directory |
| --- | --- |
| Android 9 | Allow the runtime storage request. |
| Android 10 | Allow the same request. The manifest opts into legacy storage. |
| Android 11 and later | Enable All files access in Settings and return to the game. |

With access, BepInEx uses `BepInEx_Android/<package>/BepInEx` on the current
user's primary shared volume. **Use private storage** selects
`Android/data/<package>/files/BepInEx` on that volume without requesting
storage permissions. Android returns the app-specific directory through
`getExternalFilesDir(null)`. File managers may restrict access on Android 11
and later. Uninstalling the game removes this directory.

After an in-place upgrade, the first private launch copies missing files in
`config`, `plugins` and `patchers` from `<filesDir>/standalone/BepInEx`.
The original files stay in place. If the app-specific directory is unavailable
or unwritable, the launcher uses that internal folder for the session.
The first shared launch imports missing files from the current private folder,
or from the original one if private migration has not run. Existing shared
installations keep their files. The folders do not sync after the initial copy.

.NET, Unity metadata and separate installation records for each folder stay
under `<filesDir>/standalone`. Missing bundled files are restored. The launcher
checks core and interop files against the APK. Changes to bundled plugin files
are applied only when the installed copy matches the previous bundled hash.
Keep a backup of settings before switching storage.

All files access extends to the game and the code it loads. Other writers to
the shared directory can replace plugins and patchers. On Android 9, apps
with storage permission can also modify app-specific external files. Only use a trusted
directory and trusted plugins. Disable access in Android Settings and restart
the game to switch back to private storage.
