# BepInEx.Android

Fork of [BepInEx](https://github.com/BepInEx/BepInEx) customized for running on Android IL2CPP games via the NextBep launcher.

This fork adapts the upstream BepInEx 6.0.0 preloader chain for Android: environment variable discovery, CoreCLR bootstrap via `coreclr_create_delegate`, and native interop through libfusion.so.

## Changes from upstream

- `NextCoreEntrypoint.Start()` as entry point (called from native via delegate)
- Environment variable based path discovery (`NEXT_*` vars set by libfusion)
- `NextInterop.cs` for P/Invoke back to native (logging, hook management)
- `Il2CppInteropManager` adapted for Android library loading
- Branding: `FUSION` renamed to `NEXT`, assembly names updated

## Standalone ARM64 APKs

Use the [standalone tools](build/android/standalone/README.md) to generate
IL2CPP interop and package an original IMYS or TSK APK with optional BepInEx
plugins. Download the three packaging ZIPs and `SHA256SUMS.txt` from the same release.
Extract only `BepInEx.Android.Tools.zip` alongside the managed
`BepInEx.Android.zip` and `BepInEx.Android.Launcher-arm64.zip`. Run
`python standalone.py pack original.apk unsigned.apk --plugin plugin.dll`
with Python 3.11+, .NET 10, Java 17+ and Android Build Tools on the host.
The result is aligned and ready for signing. Game files, plugins and signing
keys are supplied separately by the APK builder. The optional
`BepInEx.Android.Symbols-arm64.zip` contains native debug symbols for developers.

### Getting a crash report

With shared storage enabled, look for
`BepInEx_Android/<package>/BepInEx/BepInEx-report.txt` in the file manager.
If the game closed suddenly, reopen it once to finish saving the report.
On Android 12 and newer, the launcher automatically includes the crashing
thread's native stack trace when Android still has it. The APK includes
compact maps to look up launcher function names and source lines offline.
With private storage, tap **Share report** or **Save** when prompted.
You can also press and hold the game icon and choose **Crash report**
on supported home screens. No ADB or log reader is needed. See the
[report contents and limits](build/android/standalone/README.md#crash-reports).

## Building

GitHub Actions and Gitea Actions upload `bin/BepInEx.Android.zip` as the
`BepInEx.Android-<run number>` artifact. On GitHub, you can also start a
build from **Actions → Build → Run workflow**. Both workflows also produce
the launcher, tools and separate native symbols ZIP in
`BepInEx.Android.Standalone-<run number>`.
Version tags run the build and archive checks before publishing a prerelease.

Both services use the same [runtime build](build/android/ci/runtime/action.yml),
[standalone build](build/android/ci/standalone/action.yml) and
[exact CI SDK version](build/android/ci/global.json). Gitea supplies a
custom Zig download mirror. Local builds keep the SDK selection rules
in the root [global.json](global.json).

Install the .NET 10 SDK and PowerShell 7, and put Zig 0.14.1 on `PATH`.
Run these commands from the repository root to reproduce the CI build.
The recursive checkout includes MonoMod's nested `iced` dependency.

```bash
git submodule update --init --recursive
dotnet build BepInEx.sln -c Release_Unity
# Output: bin/Unity.IL2CPP/
pwsh -File ./pack-android.ps1
pwsh -File ./build/android/verify-package.ps1
# Output: bin/BepInEx.Android.zip
```

The build compiles [Il2CppInterop](extern/Il2CppInterop), [MonoMod](extern/MonoMod),
and [Cpp2IL](extern/Cpp2IL) from pinned source revisions. Il2CppInterop
combines the Android changes with the BepInEx upstream updates. MonoMod
uses the Android fork at `9da670d6`. Cpp2IL comes directly from
SamboyCoding's development branch. MonoMod restores Zig through NuGet.
Il2CppInterop runs `zig` directly. The package check verifies the required
runtime files and both embedded ARM64 helpers.

### Android launcher libraries

The launcher supplies Dobby and OpenSSL separately from the managed
`BepInEx.Android.zip`. To rebuild these dependencies for both 4 KiB and
16 KiB ARM64 Android devices, use Git Bash with the Android NDK, CMake,
Ninja, Python 3 and Strawberry Perl (`gmake` on PATH). For example, with
the NDK installed on drive E, run

```bash
export ANDROID_NDK_ROOT=/e/Android/Sdk/ndk/29.0.14206865
bash build/android/build-native.sh
```

The script fetches pinned sources for Dobby and OpenSSL, targets API 28,
and checks the load segments and RELRO boundaries of the stripped libraries.
It saves matching debug files under `bin/android-native/symbols/arm64-v8a/`.
Copy `libdobby.so`, `libcrypto.so` and `libssl.so` together from
`bin/android-native/arm64-v8a/` to the launcher's
`app/src/main/jniLibs/arm64-v8a/` before rebuilding the APK. Keep the
corresponding [Dobby](https://github.com/jmpews/Dobby/blob/b0176de574104726bb68dff3b77ee666300fc338/LICENSE)
and [OpenSSL](https://github.com/openssl/openssl/blob/openssl-3.5.10/LICENSE.txt)
license files with redistributed builds.

Game-provided Unity libraries may still require Android's page-size
compatibility mode. Il2CppInterop resolves exports through the native
library handle even if Android maps `libil2cpp.so` anonymously.

## Platform support

|              | Windows | macOS | Linux | Android |
|--------------|---------|-------|-------|---------|
| Unity Mono   | No     | No   | No   | N/A     |
| Unity IL2CPP | No     | No    | No   | Yes     |
| .NET / XNA   | Yes     | Mono  | Mono  | N/A     |

## Upstream resources

- [BepInEx documentation](https://docs.bepinex.dev/master/)

## License

LGPL-2.1 — same as upstream BepInEx.
