package dev.zyphernc.module

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile

class ModuleEntry : XposedModule() {
    private data class HookSpec(
        val label: String,
        val className: String,
        val methodName: String,
        val paramCount: Int? = null
    )

    companion object {
        private const val TAG = "ZypherNC"
        private const val MAX_QUEUE = 150
        private val LOGS_URI: Uri = Uri.parse("content://dev.zyphernc.module.logs")
        private val SPECS = listOf(
            HookSpec("verifyPayload", "com.gCore.core.NativeCore", "verifyPayload"),
            HookSpec("verifyDex", "com.gLoader.MainActivity", "verifyDex", paramCount = 3)
        )
    }

    private val hookedLabels = ConcurrentHashMap.newKeySet<String>()
    private val toastShown = AtomicBoolean(false)
    private val ipcWarned = AtomicBoolean(false)
    private val pendingLogs = ConcurrentLinkedQueue<LogStore.Entry>()
    private val logExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var processLabel: String = "unknown"

    @Volatile
    private var appContext: Context? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processLabel = param.processName
        emitLog(Log.INFO, "Loaded in ${param.processName} ($frameworkName API $apiVersion)")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return
        processLabel = param.packageName
        emitLog(Log.INFO, "Package ready: ${param.packageName}")

        hookContextAttach()
        tryHookAll(param.classLoader)

        runCatching {
            val onResume = Activity::class.java.getDeclaredMethod("onResume")
            hook(onResume)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        captureContext(activity)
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
            emitLog(Log.ERROR, "Failed to hook Activity.onResume", err)
        }
    }

    private fun hookContextAttach() {
        runCatching {
            val attach = Application::class.java.getDeclaredMethod("attach", Context::class.java)
            hook(attach)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val ctx = chain.args.getOrNull(0) as? Context
                    if (ctx != null) captureContext(ctx)
                    result
                }
        }.onFailure { err ->
            emitLog(Log.WARN, "Application.attach hook skipped", err)
        }
    }

    private fun captureContext(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext ?: context
        flushLogsAsync()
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
                emitLog(Log.WARN, "${spec.className}#${spec.methodName} missing; paramCounts=$foundCounts")
                return
            }
            for (method in targets) {
                val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                    method.returnType == java.lang.Boolean::class.java
                hook(method)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val argsText = runCatching { chain.args.joinToString(", ") }.getOrElse { "?" }
                        emitLog(Log.INFO, "${spec.label}($argsText) -> true")
                        if (returnsBoolean) true else null
                    }
            }
            hookedLabels.add(spec.label)
            emitLog(Log.INFO, "Hooked ${spec.className}#${spec.methodName} (${targets.size} overload)")
        }.onFailure { err ->
            if (err !is ClassNotFoundException) {
                emitLog(Log.ERROR, "Failed to hook ${spec.className}#${spec.methodName}", err)
            }
        }
    }

    private fun emitLog(priority: Int, message: String, err: Throwable? = null) {
        if (err != null) {
            log(priority, TAG, message, err)
        } else {
            log(priority, TAG, message)
        }
        val level = when (priority) {
            Log.ERROR -> "E"
            Log.WARN -> "W"
            else -> "I"
        }
        val fullMsg = if (err != null) {
            "$message (${err.javaClass.simpleName}: ${err.message})"
        } else {
            message
        }
        while (pendingLogs.size >= MAX_QUEUE) {
            pendingLogs.poll()
        }
        pendingLogs.add(
            LogStore.Entry(
                timestamp = System.currentTimeMillis(),
                level = level,
                process = processLabel,
                message = fullMsg
            )
        )
        flushLogsAsync()
    }

    private fun flushLogsAsync() {
        val ctx = appContext ?: return
        if (pendingLogs.isEmpty()) return
        logExecutor.execute {
            val batch = ArrayList<LogStore.Entry>()
            while (batch.size < 50) {
                val item = pendingLogs.poll() ?: break
                batch.add(item)
            }
            if (batch.isEmpty()) return@execute
            runCatching {
                val extras = Bundle().apply {
                    putString(LogProvider.KEY_ENTRIES_JSON, LogStore.encodeBatchJson(batch))
                }
                ctx.contentResolver.call(LOGS_URI, LogProvider.METHOD_APPEND_BATCH, null, extras)
            }.onFailure { err ->
                if (ipcWarned.compareAndSet(false, true)) {
                    log(Log.WARN, TAG, "Cache log IPC blocked: ${err.javaClass.simpleName}: ${err.message}")
                }
            }
        }
    }
}
