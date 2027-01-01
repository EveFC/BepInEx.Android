# Standalone Android Tools

Use these tools to generate IL2CPP interop and package standalone ARM64 APKs for **IMYS**, **TSK**, and other standard Unity IL2CPP games.

**Supported input & output:**

- **Input:** An original, unmodified single APK with ARM64 Unity IL2CPP, extracted native libraries, and a standard `UnityPlayerActivity` launcher. Always rebuild from the original APK — existing standalone or Frida-patched APKs are rejected.
- **Output:** Targets ARM64 devices running **Android 9 (API 28) or newer**.

---

## Using a Release

### 1. Download & Verify

Download these files from the **same release** into a clean folder:

- `BepInEx.Android.zip` (managed runtime)
- `BepInEx.Android.Launcher-arm64.zip` (native launcher)
- `BepInEx.Android.Tools.zip` (CLI tools)
- `SHA256SUMS.txt`
- *(Optional, for debugging)* `BepInEx.Android.Symbols-arm64.zip`

> **Important:** Keep `BepInEx.Android.zip` and `BepInEx.Android.Launcher-arm64.zip` zipped. The CLI checks their SHA-256 digests against the exact release they were built with.

Verify the checksums and extract **only** the tools archive:

```bash
sha256sum --ignore-missing -c SHA256SUMS.txt
python -m zipfile -e BepInEx.Android.Tools.zip .
python standalone.py --help
```

### 2. Host Requirements

- **Interop generation:** Python 3.11+ and the .NET 10 runtime.
- **APK packaging:** Also requires Java 17+ and Android SDK Build Tools `35.0.1`.
  - Set `ANDROID_HOME`, or pass `--sdk PATH` (and optionally `--build-tools VERSION`).
  - Pass `--assets DIR` if the two unopened release ZIPs are stored outside the tools directory.
- You do **not** need the NDK, Gradle, Node.js, or an installed copy of the game on your PC.

### 3. Generate Interop & Package an APK

#### IMYS

The IMYS Android plugin archive already bundles the updater, core, and Android font under `BepInEx/plugins/`. Generate interop once and reuse it across APK variants:

```bash
python standalone.py generate imys.apk imys-interop.zip
python standalone.py pack imys.apk imys-unsigned.apk --interop imys-interop.zip --plugin IMYSHook-1.2.0-Android.zip
```

#### TSK

Omit `--interop` to generate fresh interop automatically during packaging. Passing a `.dll` copies it straight into `BepInEx/plugins/`; repeat `--plugin` to add multiple DLLs or plugin ZIPs. Leave out the localization ZIP if you want the updater to download it instead:

```bash
python standalone.py pack tsk.apk tsk-unsigned.apk --plugin TSKHook.Updater.dll --plugin TSKHook.dll --plugin TSKHook-Localization-Android-zh-TW.zip
```

#### How Interop & Packaging Work

- **Unity detection & reference libs:** The tool detects the Unity version from `assets/bin/Data/globalgamemanagers` and uses the game's original ARM64 binary and metadata. Reference assemblies are fetched from `https://unity.bepinex.dev/libraries/<major.minor.build>.zip`.
- **Offline generation:** Pass `--unity-libs 6000.0.76.zip` (IMYS 3.6.50) or `--unity-libs 2021.3.25.zip` (TSK 01.03.19). Both archives are hash-pinned; verify the archive before using a new Unity engine version.
- **Interop cache:** The cache is tied to the exact original APK, runtime, and generator. Keep it in a trusted build directory — only the generated DLLs enter the packaged APK.
- **APK patching & first launch:** The packager appends a launcher DEX, keeps the game's ARM64 Unity library, replaces the Unity entry library, and reserves 1 MiB past a 16 KiB boundary in the final writable IL2CPP segment so both 4 KiB and 16 KiB devices hash the same installed image. On first launch, the launcher extracts .NET, prebuilt interop, and indexed plugins (updating the extraction ID whenever the game, launcher, or payload changes). Original game libraries may still require page-size compatibility mode on 16 KiB devices.

### 4. Sign the APK

The CLI refuses to overwrite an existing output file and verifies ZIP integrity, the file index, and 16 KiB ZIP alignment. Sign the output separately using the same keystore as your previous builds (with Android Build Tools on `PATH`):

```bash
apksigner sign --ks "$APK_KEYSTORE" --out signed.apk imys-unsigned.apk
apksigner verify --verbose --print-certs signed.apk
zipalign -c -P 16 4 signed.apk
```

---

## Building Release Assets from Source

First, build the managed runtime as described in the [root README](../../../README.md) (or copy `BepInEx.Android.zip` into `bin/`).

### Requirements

- .NET 10 SDK
- Python 3.11+
- Java 17+ JDK
- Git
- Android SDK Platform 34, Build Tools `35.0.1`, and NDK `29.0.14206865`
- CMake, Ninja, Perl, and GNU Make

### Build & Verify

Run in Bash from the repository root:

```bash
export ANDROID_NDK_ROOT="$ANDROID_HOME/ndk/29.0.14206865"
bash build/android/build-native.sh
python build/android/standalone/build_release.py --sdk "$ANDROID_HOME" --ndk "$ANDROID_NDK_ROOT"
python build/android/standalone/test_standalone.py
python build/android/standalone/verify_release.py --sdk "$ANDROID_HOME" --ndk "$ANDROID_NDK_ROOT"
```

**What this does:**

- Applies `launcher.patch` to the pinned [NextBep launcher sources](https://github.com/NextBep/BepInEx.Android.Launcher/tree/414c9de0c875b9ada0dcbf50f39ef770e3e7c7ce), builds the standalone driver and DEX, keeps the launcher's bundled .NET runtime, and swaps in the rebuilt Dobby and OpenSSL libraries.
- Compiles the interop generator against the exact DLLs inside the runtime ZIP.
- Runs a smoke test with a synthetic APK and placeholder interop (no game files required), checks stripped libraries against their debug symbol files, and verifies offline crash-report locations with LLVM.
- To test real interop generation, run the IMYS or TSK commands in [Using a Release](#using-a-release).

---

## Legacy Private APK Conversion

Use this older path from a source checkout only if you are converting an existing private standalone TSK APK to shared storage.

- **Input requirements:** Must already include the native launcher, isolated `classes3.dex`, runtime ZIPs, Unity metadata, page-specific interop hashes, and `standalone.properties`.
- **Host requirements:** Python 3.9+, a JDK, Android SDK Platform 34, Build Tools `35.0.1`, plus `aapt2-proto 8.7.3-12006047` and `protobuf-java 3.25.5` in your Gradle cache.

Run from the repository root with a new output filename:

```powershell
python build/android/standalone/bundle.py private.apk shared-unsigned.apk --sdk $env:ANDROID_SDK_ROOT
apksigner sign --ks $env:TSK_KEYSTORE --out shared.apk shared-unsigned.apk
apksigner verify --print-certs shared.apk
```

---

## Crash Reports

Crash reporting works directly on the device — no ADB, All files access, or logcat reader is required.

> **Note:** You must package a fresh APK with matching runtime, launcher, and tools builds to enable this feature. Older installations cannot report earlier crashes.

### Getting a Report

- **Shared storage:** The launcher automatically saves the latest failure to `BepInEx_Android/<package>/BepInEx/BepInEx-report.txt` on your primary shared volume.
  - Open that folder in any file manager — no button or file picker needed.
  - If the game closed suddenly, reopen it once so the launcher can finish writing the report.
  - A new failure overwrites the file; normal launches leave it untouched.
  - Because other apps with storage access can read this file, delete it once you no longer need it.
- **Private storage (or if the shared folder isn't writable):**
  - Open the game from its icon. When prompted, tap **Share report** to send it or **Save** to pick a folder like Downloads. Tap **Continue** to play without exporting.
- **Manual export (if no prompt appears):**
  - Press and hold the game icon and choose **Crash report** on home screens that support app shortcuts, or tap **Crash report** on the storage prompt after the first run.
  - Use this soon after the problem before launching the game repeatedly.

### What's Included & Privacy

The launcher keeps the current and previous sessions in the app's private no-backup directory. Automatic export writes only the affected session; the manual shortcut can export up to two sessions.

- **Included in `BepInEx-report.txt`:** Game and device versions, Unity and build info, storage mode, page size, startup milestones, selected native loader messages, BepInEx and plugin errors, and available exception traces. The managed listener writes immediately, independent of `LogOutput.log`.
- **Excluded:** Routine plugin and Unity output, configuration files, and system logs.
- **Privacy:** Common credentials, email addresses, and web URLs are filtered out on export, and nothing is uploaded automatically. Error text can still contain personal info, so only share reports with someone you trust.

### Reading Reports (Support & Developers)

- **Start with `Crash Summary`:** Each session has its own summary, game/device details, BepInEx build (tagged builds include the release version), startup stage, exception details, native backtrace, and logs. An incomplete startup or plugin error alone doesn't prove a crash — when Android reports a crash or ANR, check the separate error sections for earlier events in the same session.
- **Plugin attribution (`Loaded Plugins at Startup`):** Lists plugins that finished loading when the chainloader completed. An error may name a plugin via its load record, its own logger, or a stack frame in a single-plugin assembly — inspect the exception and stack trace before attributing the failure, since the named plugin may be the caller or just the logger.
- **Better managed stack traces:** Log the exception object directly so the stack is preserved, and compile plugins with `<DebugType>embedded</DebugType>` to embed matching Portable PDBs in the DLL. The formatter shortens source paths to file names and line numbers (optimizations or missing symbols can omit some locations).
- **Android version behavior:**
  - **Android 11+:** Checks Android's recent process exit history for a matching crash or ANR (history may occasionally be unavailable).
  - **Android 9–10:** Closing the game during an interrupted startup can also trigger the prompt. Use manual export for in-game failures that don't trigger it.
  - **Android 12+:** Reopening the game or using **Crash report** also checks Android's [native crash trace (tombstone)](https://developer.android.com/ndk/guides/debug#debug-tombstone) and extracts the signal, fault address (when available), and up to 64 frames from the crashing thread. Raw dumps (other threads, registers, memory) are discarded. If unavailable, exit reason and logs are still included.

### Native Stack Traces & Symbolication

- Frame `#00` shows where the thread stopped. **First BepInEx** points to the first launcher frame in `libmain.so` or `libnextbep.so` when present — check callers for full context.
- **Offline lookup on device:** The APK bundles compressed symbol maps for the five libraries built from source (`libmain.so`, `libnextbep.so`, `libdobby.so`, `libcrypto.so`, and `libssl.so`). When the library name and ELF build ID match, the launcher resolves relative `pc` addresses offline to function name, byte offset, and source file/line. Game, Unity, prebuilt .NET, and system libraries need their own symbols.
- **Inline call details on PC:** Extract `BepInEx.Android.Symbols-arm64.zip` from the exact same release, verify the debug file's `Build ID` matches the frame, and run the NDK's LLVM tools (replace `0x1234` with the frame's hex relative `pc`, including `0x`):

  ```bash
  llvm-readelf -n arm64-v8a/libnextbep.so.debug
  llvm-symbolizer --obj=arm64-v8a/libnextbep.so.debug --demangle --inlines 0x1234
  ```

---

## Storage

Open the game normally (or launch `com.bepinex.android.tools.StorageActivity`) to choose where BepInEx stores its files before Unity starts. Filter `logcat` by `NextBep` to see the active root directory, installed file count, and startup milestones.

### Storage Modes

- **Shared storage:** `BepInEx_Android/<package>/BepInEx` on the primary shared volume. Requires permission based on your Android version:

  | Android Version | How to Grant Access |
  | --------------- | ------------------- |
  | Android 9       | Allow the runtime storage permission prompt. |
  | Android 10      | Allow the runtime storage permission prompt (manifest opts into legacy storage). |
  | Android 11+     | Enable **All files access** in Settings, then return to the game. |

- **Private storage** (*Use private storage*): `Android/data/<package>/files/BepInEx` via `getExternalFilesDir(null)` — requires no storage permissions. File managers may restrict access on Android 11+, and uninstalling the game removes this folder.

### Upgrades & Migration

- **In-place upgrade (private):** The first private launch copies missing files in `config`, `plugins`, and `patchers` from `<filesDir>/standalone/BepInEx` while leaving the originals intact. If app-specific external storage is unavailable or unwritable, the launcher falls back to that internal folder for the session.
- **Switching to shared:** The first shared launch imports missing files from the current private folder (or the original internal folder if private migration hasn't run). Existing shared installations keep their files.
- **No ongoing sync:** Folders do not sync after the initial copy — back up your settings before switching storage modes.
- **Internal runtime files:** `.NET`, Unity metadata, and per-folder installation records stay under `<filesDir>/standalone`. Missing bundled files are restored automatically; core and interop files are checked against the APK, while bundled plugin files are updated only if the installed copy still matches the previous bundled hash.

### Security & Switching Back

- **All files access** applies to the game and any code it loads. Other apps that can write to the shared directory can replace plugins and patchers (on Android 9, apps with storage permission can also modify app-specific external files). Only use trusted folders and plugins.
- To switch back to private storage, revoke storage / All files access in Android Settings and restart the game.
