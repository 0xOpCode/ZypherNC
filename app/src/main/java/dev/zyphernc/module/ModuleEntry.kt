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
        private const val TARGET_CLASS = "com.gCore.core.NativeCore"
        private const val TARGET_METHOD = "verifyPayload"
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
            val targets = clazz.declaredMethods.filter { it.name == TARGET_METHOD }
            if (targets.isEmpty()) {
                log(Log.WARN, TAG, "$TARGET_CLASS located without $TARGET_METHOD")
                return
            }
            for (method in targets) {
                val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                    method.returnType == java.lang.Boolean::class.java
                hook(method)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { _ ->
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
