# ZypherNC

<p align="center">
  <img src="assets/logo.png" width="160" alt="ZypherNC Logo" />
</p>

Learning my first module for Vector / LSPosed using the modern `libxposed` API (API 101-102).

## Features

- Hooks `com.gCore.core.NativeCore.verifyPayload` and `com.gLoader.MainActivity.verifyDex(a, b, c)` to return `true`, and shows a Toast listing hooked targets.
- Checks GitHub Releases (`0xOpCode/ZypherNC`) in-app and downloads plus installs signed APK updates.
- Builds signed debug and release APKs on GitHub Actions and publishes direct `.apk` assets to Releases.

## Structure

- [ModuleEntry.kt](app/src/main/java/dev/zyphernc/module/ModuleEntry.kt): `XposedModule` entry point and hook scaffold.
- [MainActivity.kt](app/src/main/java/dev/zyphernc/module/MainActivity.kt): Module status and in-app updater UI.
- [AppUpdater.kt](app/src/main/java/dev/zyphernc/module/AppUpdater.kt): GitHub Releases API check, APK download, and `FileProvider` install trigger.
- [module.prop](app/src/main/resources/META-INF/xposed/module.prop): Declares `minApiVersion=101`, `targetApiVersion=102`, `staticScope=false`, `autoHotReload=true`.
- [build.yml](.github/workflows/build.yml): Signs APKs and publishes direct `.apk` GitHub Releases on `main`.
