# ZypherNC

<p align="center">
  <img src="assets/logo.png" width="160" alt="ZypherNC Logo" />
</p>

Learning my first module for Vector / LSPosed using the modern `libxposed` API (API 101-102).

## Features

- Intercepts `java.net.URL.openConnection()` / `HttpsURLConnection` against custom rules configured in the in-app **Rules** tab and returns custom status codes plus response bodies without sending network traffic.
- Scans the scoped app's native library directory (and APK `lib/` entries), logs `.so` count and names, and dynamically hooks `isValid` inside loaded ELF libraries via Vector's `native_init` API (`libzypher_native.so`) to return `true`.
- Hooks `com.gCore.core.NativeCore.verifyPayload`, `com.gLoader.MainActivity.verifyApk/verifyDex/verifyLib(String, String, String)`, and `com.gLoader.MainActivity.manualMode(String)` (writing `native_session.bin` with `"1GOL"` and `0600` permissions), showing a Toast listing hooked targets.
- Streams hook logs to `ZypherNC` app cache via `LogProvider` (`zyphernc_logs.jsonl`) with an in-app filterable Logs viewer.
- Checks GitHub Releases (`0xOpCode/ZypherNC`) in-app and downloads plus installs signed APK updates.
- Builds signed debug and release APKs on GitHub Actions and publishes direct `.apk` assets to Releases.

## Structure

- [ModuleEntry.kt](app/src/main/java/dev/zyphernc/module/ModuleEntry.kt): `XposedModule` entry point and hook scaffold.
- [MainActivity.kt](app/src/main/java/dev/zyphernc/module/MainActivity.kt): Module status, cached Logs viewer, and in-app updater UI.
- [LogStore.kt](app/src/main/java/dev/zyphernc/module/LogStore.kt) & [LogProvider.kt](app/src/main/java/dev/zyphernc/module/LogProvider.kt): Cross-process log ingestion into app `cacheDir`.
- [AppUpdater.kt](app/src/main/java/dev/zyphernc/module/AppUpdater.kt): GitHub Releases API check, APK download, and `FileProvider` install trigger.
- [module.prop](app/src/main/resources/META-INF/xposed/module.prop): Declares `minApiVersion=101`, `targetApiVersion=102`, `staticScope=false`, `autoHotReload=true`.
- [build.yml](.github/workflows/build.yml): Signs APKs and publishes direct `.apk` GitHub Releases on `main`.
