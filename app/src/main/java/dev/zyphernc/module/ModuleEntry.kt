package dev.zyphernc.module

import android.util.Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class ModuleEntry : XposedModule() {
    companion object {
        private const val TAG = "ZypherNC"
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "Loaded in ${param.processName} via $frameworkName API $apiVersion")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return
        log(Log.INFO, TAG, "Package ready: ${param.packageName}")

        // Replace target class/method names after inspecting your test APK in jadx.
        // val targetPackage = "com.example.targetapp"
        // if (param.packageName != targetPackage) return
        //
        // runCatching {
        //     val clazz = Class.forName("com.example.targetapp.FeatureFlag", true, param.classLoader)
        //     val method = clazz.getDeclaredMethod("isUnlocked")
        //     hook(method)
        //         .setExceptionMode(ExceptionMode.PROTECTIVE)
        //         .intercept { chain ->
        //             log(Log.INFO, TAG, "Intercepted isUnlocked()")
        //             true
        //         }
        // }.onFailure { err ->
        //     log(Log.ERROR, TAG, "Hook setup failed", err)
        // }
    }
}
