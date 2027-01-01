# BepInEx on Android

Fork of [NextBep](https://github.com/NextBep/BepInEx.Android)

It mainly focuses on [IMYS](https://github.com/IrisMystery/IMYSHook-frida) and [TSK](https://github.com/TSKModding/TSKHook-frida), but you can try it with your favourite game!

## Packaging a Standalone ARM64 APK

You can use the [standalone tools](build/android/standalone/README.md) to generate IL2CPP interop assemblies and patch an Android ARM64 IL2CPP game APK with optional BepInEx plugins.

### Requirements

- Python 3.11+
- .NET 10
- Java 17+
- Android Build Tools
- Your own original game APK, plugins, and signing key

### Quick Start

1. Download these files from the same release:
   - `BepInEx.Android.Tools.zip`
   - `BepInEx.Android.zip` (managed runtime)
   - `BepInEx.Android.Launcher-arm64.zip`
   - `SHA256SUMS.txt`
   - *(Optional, for developers)* `BepInEx.Android.Symbols-arm64.zip` for native debug symbols
2. Extract **only** `BepInEx.Android.Tools.zip` into the same folder as `BepInEx.Android.zip` and `BepInEx.Android.Launcher-arm64.zip` (leave those two zipped).
3. Run the packager:

   ```bash
   python standalone.py pack original.apk unsigned.apk --plugin plugin.dll
   ```

4. Sign `unsigned.apk` with your own keystore — the output is already aligned and ready for signing.

See the [standalone tools guide](build/android/standalone/README.md) for full usage, game-specific examples, and signing commands.

## Getting a Crash Report

No ADB or logcat tool is needed to grab a crash report:

- **Shared storage:** Open your file manager and look for `BepInEx_Android/<package>/BepInEx/BepInEx-report.txt`. If the game closed suddenly, reopen it once so it can finish saving the report.
- **Private storage:** Tap **Share report** or **Save** when prompted. On supported home screens, you can also press and hold the game icon and choose **Crash report**.

On Android 12 and newer, the launcher automatically includes the crashing thread's native stack trace when Android still has it. The APK also bundles compact offline symbol maps so launcher function names and source lines can be resolved right on the device.

See [report contents and limits](build/android/standalone/README.md#crash-reports) for more details.

## Building from Source

### Local Build

Install the **.NET 10 SDK**, **PowerShell 7** (`pwsh`), and put **Zig 0.14.1** on your `PATH`. Then run the following from the repository root (recursive submodules are needed for MonoMod's nested `iced` dependency):

```bash
git submodule update --init --recursive
dotnet build BepInEx.sln -c Release_Unity
# Output: bin/Unity.IL2CPP/
pwsh -File ./pack-android.ps1
pwsh -File ./build/android/verify-package.ps1
# Output: bin/BepInEx.Android.zip
```

**What this builds:**

- [Il2CppInterop](extern/Il2CppInterop) — Android changes combined with upstream BepInEx updates (invokes `zig` directly).
- [MonoMod](extern/MonoMod) — Android fork at `9da670d6` (restores Zig via NuGet).
- [Cpp2IL](extern/Cpp2IL) — SamboyCoding's development branch.
- `verify-package.ps1` checks that all required runtime files and both embedded ARM64 helpers are present in the final ZIP.

### CI Builds

GitHub Actions and Gitea Actions both run the same [runtime build](build/android/ci/runtime/action.yml), [standalone build](build/android/ci/standalone/action.yml), and [pinned CI SDK version](build/android/ci/global.json) (Gitea uses a custom Zig download mirror; local builds use the root [global.json](global.json)):

- `BepInEx.Android-<run number>` — contains `bin/BepInEx.Android.zip`.
- `BepInEx.Android.Standalone-<run number>` — contains the launcher, standalone tools, and native symbols ZIPs.
- On GitHub, you can trigger a build manually under **Actions → Build → Run workflow**.
- Pushing a version tag runs the build and archive checks before publishing a prerelease.

### Rebuilding Launcher Native Libraries

The launcher ships **Dobby** and **OpenSSL** separately from `BepInEx.Android.zip`. To rebuild them for both 4 KiB and 16 KiB ARM64 Android devices, use Git Bash with:

- Android NDK
- CMake and Ninja
- Python 3
- Strawberry Perl (`gmake` on `PATH`)

For example, if your NDK is installed on drive `E`:

```bash
export ANDROID_NDK_ROOT=/e/Android/Sdk/ndk/29.0.14206865
bash build/android/build-native.sh
```

The script fetches pinned sources for Dobby and OpenSSL, targets API 28, verifies load segments and RELRO boundaries on the stripped libraries, and saves matching debug symbols to `bin/android-native/symbols/arm64-v8a/`.

To use the rebuilt libraries:

1. Copy `libdobby.so`, `libcrypto.so`, and `libssl.so` together from `bin/android-native/arm64-v8a/` into the launcher's `app/src/main/jniLibs/arm64-v8a/`.
2. Rebuild the launcher APK.
3. Keep the [Dobby](https://github.com/jmpews/Dobby/blob/b0176de574104726bb68dff3b77ee666300fc338/LICENSE) and [OpenSSL](https://github.com/openssl/openssl/blob/openssl-3.5.10/LICENSE.txt) license files with any redistributed builds.

> **Note:** Game-provided Unity libraries may still require Android's page-size compatibility mode on 16 KiB devices. Il2CppInterop resolves exports through the native library handle even when Android maps `libil2cpp.so` anonymously.

## Platform Support

|              | Windows | macOS | Linux | Android |
| ------------ | ------- | ----- | ----- | ------- |
| Unity Mono   | No      | No    | No    | N/A     |
| Unity IL2CPP | No      | No    | No    | Yes     |
| .NET / XNA   | Yes     | Mono  | Mono  | N/A     |

## Upstream Resources

- [BepInEx documentation](https://docs.bepinex.dev/master/)

## License

LGPL-2.1 — same as upstream BepInEx.
