# Shared BepInEx directory for standalone TSK

This packaging step takes an existing private standalone TSK APK. The input must
already include the native launcher, its isolated `classes3.dex`, runtime ZIPs,
Unity metadata, page-specific interop hashes and `standalone.properties`.
The current input declares both legacy storage permissions and targets API 30.

Use Python 3.9+, a JDK, Android SDK platform 34 and Build Tools 35.0.1. The host
manifest editor uses aapt2-proto 8.7.3-12006047 and protobuf-java 3.25.5 from
the Gradle cache. Run from the repository root with a new output file.

```powershell
python build/android/standalone/bundle.py private.apk shared-unsigned.apk --sdk $env:ANDROID_SDK_ROOT
apksigner sign --ks $env:TSK_KEYSTORE --out shared.apk shared-unsigned.apk
apksigner verify --print-certs shared.apk
```

For in-place updates, sign with the same key as the installed APK. Use the app
icon or launch `com.bepinex.android.tools.StorageActivity` to see the storage
choice before Unity starts. Filter logcat by `NextBep` to see the actual root,
number of files installed and startup milestones.

| Device | Access for the shared directory |
| --- | --- |
| Android 9 | Allow the runtime storage request. |
| Android 10 | Allow the same request. The manifest opts into legacy storage. |
| Android 11 and later | Enable All files access in Settings and return to TSK. |

With access, BepInEx uses `BepInEx_Android/<package>/BepInEx` on the current
user's primary shared volume. With private storage selected, it uses
`<filesDir>/standalone/BepInEx`. Both modes keep .NET, Unity metadata and
extraction records under `<filesDir>/standalone`.

The first shared launch imports missing config, plugins and patchers from
the old private tree. The private copy remains available. Later launches use
independent copies. Missing bundled files are restored, and bundled core and
interop files are checked against the APK. Changes to bundled plugin files
are applied only when the installed copy matches the previous bundled hash.
Keep a backup of settings before switching storage.

All files access extends to the game and the code it loads. Other writers to
the shared directory can replace plugins and patchers. Only use a trusted
directory and trusted plugins. Disable access in Android Settings and restart
the game to switch back to private storage.
