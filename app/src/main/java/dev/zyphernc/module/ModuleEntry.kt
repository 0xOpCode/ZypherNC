package dev.zyphernc.module

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class ModuleEntry : XposedModule() {
    private data class HookSpec(
        val label: String,
        val className: String,
        val methodName: String,
        val paramCount: Int? = null
    )

    companion object {
        private const val TAG = "ZypherNC"
        private val SPECS = listOf(
            HookSpec("verifyPayload", "com.gCore.core.NativeCore", "verifyPayload"),
            HookSpec("verifyDex", "com.gLoader.MainActivity", "verifyDex", paramCount = 3)
        )
    }

    private val hookedLabels = ConcurrentHashMap.newKeySet<String>()
    private val toastShown = AtomicBoolean(false)

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return

        tryHookAll(param.classLoader)

        runCatching {
            val onResume = Activity::class.java.getDeclaredMethod("onResume")
            hook(onResume)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        if (hookedLabels.size < SPECS.size) {
                            tryHookAll(activity.classLoader)
                        }
                        if (toastShown.compareAndSet(false, true)) {
                            val msg = if (hookedLabels.isNotEmpty()) {
                                "ZypherNC: Hooked ${hookedLabels.sorted().joinToString(", ")}"
                            } else {
                                "ZypherNC: Targets not found"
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

    private fun tryHookAll(classLoader: ClassLoader?) {
        if (classLoader == null) return
        for (spec in SPECS) {
            if (hookedLabels.contains(spec.label)) continue
            tryHookSpec(classLoader, spec)
        }
    }

    private fun tryHookSpec(classLoader: ClassLoader, spec: HookSpec) {
        runCatching {
            val clazz = Class.forName(spec.className, false, classLoader)
            val targets = clazz.declaredMethods.filter { method ->
                method.name == spec.methodName &&
                    (spec.paramCount == null || method.parameterCount == spec.paramCount)
            }
            if (targets.isEmpty()) {
                val foundCounts = clazz.declaredMethods
                    .filter { it.name == spec.methodName }
                    .map { it.parameterCount }
                log(Log.WARN, TAG, "${spec.className}#${spec.methodName} missing; paramCounts=$foundCounts")
                return
            }
            for (method in targets) {
                val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                    method.returnType == java.lang.Boolean::class.java
                hook(method)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        runCatching {
                            log(Log.INFO, TAG, "${spec.label}(${chain.args.joinToString()}) -> true")
                        }
                        if (returnsBoolean) true else null
                    }
            }
            hookedLabels.add(spec.label)
            log(Log.INFO, TAG, "Hooked ${spec.className}#${spec.methodName} (${targets.size} overload)")
        }.onFailure { err ->
            if (err !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "Failed to hook ${spec.className}#${spec.methodName}", err)
            }
        }
    }
}
