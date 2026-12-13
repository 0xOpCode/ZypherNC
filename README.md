# ZypherNC

Learning my first module for Vector / LSPosed using the modern `libxposed` API (API 101-102).

## Structure

- [ModuleEntry.kt](app/src/main/java/dev/zyphernc/module/ModuleEntry.kt): `XposedModule` entry point and hook scaffold.
- [MainActivity.kt](app/src/main/java/dev/zyphernc/module/MainActivity.kt): Binder status UI using `libxposed-service`.
- [module.prop](app/src/main/resources/META-INF/xposed/module.prop): Declares `minApiVersion=101`, `targetApiVersion=102`, `staticScope=false`, `autoHotReload=true`.
- [java_init.list](app/src/main/resources/META-INF/xposed/java_init.list): Registers `dev.zyphernc.module.ModuleEntry`.
- [build.yml](.github/workflows/build.yml): Builds debug and release APKs on GitHub Actions.

## Cloud Build Workflow

1. Edit [ModuleEntry.kt](app/src/main/java/dev/zyphernc/module/ModuleEntry.kt) locally.
2. Commit and push to `main`.
3. Download `zyphernc-debug-apk` or `zyphernc-release-apk` from the GitHub Actions run.
4. Install the APK on a rooted test device with Vector, enable **ZypherNC**, select your target app in Scope, and force-stop the target app.
