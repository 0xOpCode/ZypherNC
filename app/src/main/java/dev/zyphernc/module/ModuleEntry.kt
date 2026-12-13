package dev.zyphernc.module

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.atomic.AtomicBoolean

class ModuleEntry : XposedModule() {
    companion object {
        private const val TAG = "ZypherNC"
        private const val TARGET_CLASS = "com.gLoader.MainActivity"
        private const val TARGET_METHOD = "verifyDex"
        private const val TARGET_PARAM_COUNT = 3
    }

    private val targetHooked = AtomicBoolean(false)
    private val toastShown = AtomicBoolean(false)

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return

        tryHookTarget(param.classLoader)

        runCatching {
            val onResume = Activity::class.java.getDeclaredMethod("onResume")
            hook(onResume)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        if (!targetHooked.get()) {
                            tryHookTarget(activity.classLoader)
                        }
                        if (toastShown.compareAndSet(false, true)) {
                            val msg = if (targetHooked.get()) {
                                "ZypherNC: Hooked"
                            } else {
                                "ZypherNC: Target not found"
                            }
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    result
                }
        }.onFailure { err ->
            log(Log.ERROR, TAG, "Failed to hook Activity.onResume", err)
        }
    }

    private fun tryHookTarget(classLoader: ClassLoader?) {
        if (classLoader == null || targetHooked.get()) return
        runCatching {
            val clazz = Class.forName(TARGET_CLASS, false, classLoader)
            val targets = clazz.declaredMethods.filter {
                it.name == TARGET_METHOD && it.parameterCount == TARGET_PARAM_COUNT
            }
            if (targets.isEmpty()) {
                val foundCounts = clazz.declaredMethods
                    .filter { it.name == TARGET_METHOD }
                    .map { it.parameterCount }
                log(Log.WARN, TAG, "$TARGET_CLASS#$TARGET_METHOD(3 args) missing; found paramCounts=$foundCounts")
                return
            }
            for (method in targets) {
                val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                    method.returnType == java.lang.Boolean::class.java
                hook(method)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val a = chain.args.getOrNull(0)
                        val b = chain.args.getOrNull(1)
                        val c = chain.args.getOrNull(2)
                        runCatching {
                            log(Log.INFO, TAG, "verifyDex(a=$a, b=$b, c=$c) -> true")
                        }
                        if (returnsBoolean) true else null
                    }
            }
            targetHooked.set(true)
            log(Log.INFO, TAG, "Hooked $TARGET_CLASS#$TARGET_METHOD (${targets.size} overload)")
        }.onFailure { err ->
            if (err !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "Failed to hook $TARGET_CLASS#$TARGET_METHOD", err)
            }
        }
    }
}
