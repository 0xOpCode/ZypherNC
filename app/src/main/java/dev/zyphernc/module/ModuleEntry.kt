package dev.zyphernc.module

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import dalvik.system.BaseDexClassLoader
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Modifier
import java.net.Proxy
import java.net.URL
import java.util.ArrayDeque
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlin.concurrent.Volatile

class ModuleEntry : XposedModule() {
    private data class HookSpec(
        val label: String,
        val className: String,
        val methodName: String,
        val paramCount: Int? = null,
        val writeSessionOnCall: Boolean = false
    )

    private data class SliderOverrideSpec(
        val seekBarIdName: String,
        val labelIdName: String,
        val origMax: Int,
        val origDefault: Int,
        val newMax: Int,
        val newDefault: Int
    )

    private data class SliderResIds(
        val aimRange: Int,
        val valueRange: Int,
        val aimDistance: Int,
        val valueDistance: Int
    ) {
        val hasAny: Boolean
            get() = aimRange != 0 || valueRange != 0 || aimDistance != 0 || valueDistance != 0
    }

    companion object {
        private const val TAG = "ZypherNC"
        private const val MAX_QUEUE = 150
        private const val NATIVE_LIB_FILE = "libzypher_native.so"
        private const val SESSION_FILE_NAME = "native_session.bin"
        private val SESSION_MAGIC = byteArrayOf(0x31, 0x47, 0x4F, 0x4C)
        private val LOGS_URI: Uri = Uri.parse("content://dev.zyphernc.module.logs")
        private val SLIDER_SPECS = listOf(
            SliderOverrideSpec("aim_range", "ValueRange", 120, 100, 1200, 150),
            SliderOverrideSpec("aim_distance", "ValueDistance", 150, 120, 500, 200)
        )
        private val SPECS = listOf(
            HookSpec("verifyPayload", "com.gCore.core.NativeCore", "verifyPayload"),
            HookSpec("verifyApk", "com.gLoader.MainActivity", "verifyApk"),
            HookSpec("verifyDex", "com.gLoader.MainActivity", "verifyDex"),
            HookSpec("verifyLib", "com.gLoader.MainActivity", "verifyLib"),
            HookSpec(
                label = "manualMode",
                className = "com.gLoader.MainActivity",
                methodName = "manualMode",
                paramCount = 1,
                writeSessionOnCall = true
            )
        )
    }

    private val hookedLabels = ConcurrentHashMap.newKeySet<String>()
    private val hookedMethodKeys = ConcurrentHashMap.newKeySet<String>()
    private val deoptimizedClasses = ConcurrentHashMap.newKeySet<Int>()
    private val missLogged = ConcurrentHashMap.newKeySet<String>()
    private val scannedPackages = ConcurrentHashMap.newKeySet<String>()
    private val nativeLoaded = AtomicBoolean(false)
    private val coreHooksInstalled = AtomicBoolean(false)
    private val remotePrefsInit = AtomicBoolean(false)
    private val toastShown = AtomicBoolean(false)
    private val ipcWarned = AtomicBoolean(false)
    private val pendingLogs = ConcurrentLinkedQueue<LogStore.Entry>()
    private val logExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var processLabel: String = "unknown"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var mockRules: List<MockRuleStore.Rule> = emptyList()

    @Volatile
    private var logConfig: MockRuleStore.LogConfig = MockRuleStore.LogConfig()

    @Volatile
    private var toastConfig: MockRuleStore.ToastConfig = MockRuleStore.ToastConfig()

    @Volatile
    private var hookToggles: Map<String, Boolean> = emptyMap()

    @Volatile
    private var customLibs: List<CustomLibStore.CustomLib> = emptyList()

    private val loadedCustomLibIds = ConcurrentHashMap.newKeySet<String>()
    private val bypassMock = ThreadLocal<Boolean>()
    private val inSliderGuard = ThreadLocal<Boolean>()
    private val inflateDepth = ThreadLocal<Int>()
    private val sliderIdsByRes = ConcurrentHashMap<Int, SliderResIds>()
    private val appliedSliderViews: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val appliedSetProgressOnce: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val loggedSliders = ConcurrentHashMap.newKeySet<String>()

    private external fun nativeIsReady(): Boolean

    private external fun nativeSetEnabled(enabled: Boolean)

    private external fun nativeConfigure(nativeLibDir: String, libNamesCsv: String)

    private external fun nativeLoadCustomLib(
        key: String,
        srcFd: Int,
        diskPath: String,
        cacheDir: String
    ): String

    private external fun nativeGetNextLineState(): Int

    private external fun nativeSetDumpDir(dirPath: String)

    private fun isHookEnabled(key: String): Boolean = hookToggles[key] ?: true

    fun onNativeLog(level: Int, message: String) {
        if (message.startsWith("Hooked native ")) {
            hookedLabels.add("native:isValid")
        }
        val mapped = when {
            level >= Log.ERROR -> Log.ERROR
            level == Log.WARN -> Log.WARN
            else -> Log.INFO
        }
        emitLog(mapped, message, category = LogStore.CAT_NATIVE)
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processLabel = param.processName
        emitLog(Log.INFO, "Loaded in ${param.processName} ($frameworkName API $apiVersion)")
        ensureNativeEngineLoaded()
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.isFirstPackage) {
            processLabel = param.packageName
        }
        emitLog(Log.INFO, "Package ready: ${param.packageName} (first=${param.isFirstPackage})")
        ensureNativeEngineLoaded()
        initRemoteRuleSync()
        inspectTargetNativeLibs(param.packageName, param.applicationInfo)

        if (coreHooksInstalled.compareAndSet(false, true)) {
            hookContextAttach()
            hookHttpUrlConnection()
            hookDynamicLoaders()
            hookActivityLifecycle()
            hookAimSliders()
        }

        tryHookAll(param.classLoader, reportMiss = param.isFirstPackage)
    }

    private fun ensureNativeEngineLoaded() {
        if (!nativeLoaded.compareAndSet(false, true)) return
        runCatching {
            val nativeDir = moduleApplicationInfo.nativeLibraryDir
            val soFile = if (!nativeDir.isNullOrBlank()) File(nativeDir, NATIVE_LIB_FILE) else null
            if (soFile != null && soFile.exists()) {
                System.load(soFile.absolutePath)
            } else {
                System.loadLibrary("zypher_native")
            }
            emitLog(Log.INFO, "Native engine loaded (ready=${nativeIsReady()})")
            if (nativeIsReady()) {
                nativeSetEnabled(isHookEnabled(MockRuleStore.HOOK_NATIVE_IS_VALID))
            }
        }.onFailure { err ->
            emitLog(Log.ERROR, "Failed to load $NATIVE_LIB_FILE", err)
        }
    }

    private fun inspectTargetNativeLibs(packageName: String, appInfo: ApplicationInfo) {
        if (!scannedPackages.add(packageName)) return
        val libDirPath = appInfo.nativeLibraryDir.orEmpty()
        val diskLibs = if (libDirPath.isNotBlank()) {
            File(libDirPath)
                .takeIf { it.isDirectory }
                ?.listFiles { file -> file.isFile && file.extension == "so" }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
        } else {
            emptyList()
        }

        if (diskLibs.isNotEmpty()) {
            emitLog(
                Log.INFO,
                "Lib dir ($libDirPath): ${diskLibs.size} libs -> [${diskLibs.joinToString(", ")}]",
                category = LogStore.CAT_LIBS
            )
        }

        val apkLibs = if (diskLibs.isEmpty()) scanApkNativeLibs(appInfo) else emptyList()
        if (diskLibs.isEmpty()) {
            if (apkLibs.isNotEmpty()) {
                emitLog(
                    Log.INFO,
                    "APK lib entries ($libDirPath empty): ${apkLibs.size} libs -> [${apkLibs.joinToString(", ")}]",
                    category = LogStore.CAT_LIBS
                )
            } else {
                emitLog(
                    Log.WARN,
                    "No .so libs found in $libDirPath or APK for $packageName",
                    category = LogStore.CAT_LIBS
                )
            }
        }

        val allNames = (diskLibs + apkLibs).distinct()
        runCatching {
            if (nativeIsReady()) {
                nativeConfigure(libDirPath, allNames.joinToString(","))
            }
        }.onFailure { err ->
            emitLog(Log.ERROR, "nativeConfigure failed", err)
        }
    }

    private fun scanApkNativeLibs(appInfo: ApplicationInfo): List<String> {
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val abiPrefix = if (abi.isNotEmpty()) "lib/$abi/" else "lib/"
        val paths = buildList {
            appInfo.sourceDir?.let(::add)
            appInfo.splitSourceDirs?.let(::addAll)
        }
        val names = LinkedHashSet<String>()
        for (apkPath in paths) {
            runCatching {
                ZipFile(apkPath).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entryName = entries.nextElement().name
                        if (entryName.startsWith(abiPrefix) && entryName.endsWith(".so")) {
                            names.add(entryName.substringAfterLast('/'))
                        }
                    }
                }
            }
        }
        return names.sorted()
    }

    private fun initRemoteRuleSync() {
        if (!remotePrefsInit.compareAndSet(false, true)) return
        runCatching {
            val prefs = getRemotePreferences(MockRuleStore.REMOTE_PREFS_GROUP)
            mockRules = MockRuleStore.decode(prefs.getString(MockRuleStore.KEY_RULES_JSON, null))
            logConfig = MockRuleStore.decodeLogConfig(prefs.getString(MockRuleStore.KEY_LOG_CONFIG_JSON, null))
            toastConfig = MockRuleStore.decodeToastConfig(prefs.getString(MockRuleStore.KEY_TOAST_CONFIG_JSON, null))
            hookToggles = MockRuleStore.decodeHookToggles(prefs.getString(MockRuleStore.KEY_HOOK_TOGGLES_JSON, null))
            customLibs = CustomLibStore.decode(prefs.getString(CustomLibStore.KEY_CUSTOM_LIBS_JSON, null))
            if (nativeIsReady()) {
                nativeSetEnabled(isHookEnabled(MockRuleStore.HOOK_NATIVE_IS_VALID))
            }
            emitLog(Log.INFO, "Loaded ${mockRules.size} HTTP mock rules", category = LogStore.CAT_HTTP_MOCK)
            prefs.registerOnSharedPreferenceChangeListener { shared, key ->
                when (key) {
                    MockRuleStore.KEY_RULES_JSON -> {
                        mockRules = MockRuleStore.decode(shared.getString(MockRuleStore.KEY_RULES_JSON, null))
                        emitLog(Log.INFO, "Reloaded ${mockRules.size} HTTP mock rules", category = LogStore.CAT_HTTP_MOCK)
                    }
                    MockRuleStore.KEY_LOG_CONFIG_JSON -> {
                        logConfig = MockRuleStore.decodeLogConfig(shared.getString(MockRuleStore.KEY_LOG_CONFIG_JSON, null))
                    }
                    MockRuleStore.KEY_TOAST_CONFIG_JSON -> {
                        toastConfig = MockRuleStore.decodeToastConfig(shared.getString(MockRuleStore.KEY_TOAST_CONFIG_JSON, null))
                    }
                    MockRuleStore.KEY_HOOK_TOGGLES_JSON -> {
                        hookToggles = MockRuleStore.decodeHookToggles(shared.getString(MockRuleStore.KEY_HOOK_TOGGLES_JSON, null))
                        if (nativeIsReady()) {
                            nativeSetEnabled(isHookEnabled(MockRuleStore.HOOK_NATIVE_IS_VALID))
                        }
                    }
                    CustomLibStore.KEY_CUSTOM_LIBS_JSON -> {
                        customLibs = CustomLibStore.decode(shared.getString(CustomLibStore.KEY_CUSTOM_LIBS_JSON, null))
                        val ctx = appContext
                        if (ctx != null) {
                            Handler(Looper.getMainLooper()).post { loadEnabledCustomLibs(ctx) }
                        }
                    }
                }
            }
        }.onFailure { err ->
            emitLog(Log.WARN, "Remote HTTP rules unavailable", err, category = LogStore.CAT_HTTP_MOCK)
        }
    }

    private fun hookHttpUrlConnection() {
        val methods = listOfNotNull(
            runCatching { URL::class.java.getDeclaredMethod("openConnection") }.getOrNull(),
            runCatching { URL::class.java.getDeclaredMethod("openConnection", Proxy::class.java) }.getOrNull()
        )
        for (m in methods) {
            runCatching {
                hook(m)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (bypassMock.get() == true) {
                            return@intercept chain.proceed()
                        }
                        val url = chain.thisObject as? URL ?: return@intercept chain.proceed()
                        val proto = url.protocol
                        if (proto != "http" && proto != "https") {
                            return@intercept chain.proceed()
                        }
                        val urlStr = url.toString()
                        val proxyArg = chain.args.getOrNull(0) as? Proxy
                        if (!isHookEnabled(MockRuleStore.HOOK_HTTP_MOCK)) {
                            if (logConfig.allows(LogStore.CAT_HTTP_RAW)) {
                                emitLog(Log.INFO, "HTTP $urlStr", category = LogStore.CAT_HTTP_RAW)
                            }
                            return@intercept chain.proceed()
                        }
                        val matches = MockRuleStore.findMatches(mockRules, urlStr)
                        if (matches.isEmpty()) {
                            if (logConfig.allows(LogStore.CAT_HTTP_RAW)) {
                                emitLog(Log.INFO, "HTTP $urlStr", category = LogStore.CAT_HTTP_RAW)
                            }
                            return@intercept chain.proceed()
                        }
                        MockHttpsURLConnection(
                            url = url,
                            candidateRules = matches,
                            proxy = proxyArg,
                            bypassProvider = { bypassMock.set(true) },
                            clearBypassProvider = { bypassMock.remove() }
                        ) { method, targetUrl, reqBytes, rule ->
                            emitLog(
                                Log.INFO,
                                "MOCK $method $targetUrl -> HTTP ${rule.statusCode} (req=${reqBytes}B, resp=${rule.responseBody.length}c)",
                                category = LogStore.CAT_HTTP_MOCK
                            )
                        }
                    }
            }.onFailure { err ->
                emitLog(Log.WARN, "URL.openConnection hook skipped", err, category = LogStore.CAT_HTTP_MOCK)
            }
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
                    if (ctx != null) {
                        captureContext(ctx)
                        tryHookAll(ctx.classLoader, reportMiss = false)
                    }
                    result
                }
        }.onFailure { err ->
            emitLog(Log.WARN, "Application.attach hook skipped", err)
        }
    }

    private fun hookDynamicLoaders() {
        runCatching {
            for (ctor in BaseDexClassLoader::class.java.declaredConstructors) {
                hook(ctor)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        val loader = chain.thisObject as? ClassLoader
                        if (loader != null) {
                            tryHookAll(loader, reportMiss = false)
                        }
                        result
                    }
            }
        }.onFailure { err ->
            emitLog(Log.WARN, "BaseDexClassLoader watch skipped", err)
        }
    }

    private fun hookActivityLifecycle() {
        runCatching {
            val onCreate = Activity::class.java.getDeclaredMethod("onCreate", Bundle::class.java)
            hook(onCreate)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        captureContext(activity)
                        tryHookAll(activity.javaClass.classLoader, reportMiss = false)
                    }
                    chain.proceed()
                }
        }.onFailure { err ->
            emitLog(Log.WARN, "Activity.onCreate hook skipped", err)
        }

        runCatching {
            val onResume = Activity::class.java.getDeclaredMethod("onResume")
            hook(onResume)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        captureContext(activity)
                        tryHookAll(activity.javaClass.classLoader, reportMiss = false)
                        if (isHookEnabled(MockRuleStore.HOOK_AIM_SLIDERS)) {
                            activity.window?.decorView?.let(::applyAimSliderTree)
                        }
                        if (toastConfig.enabled && toastShown.compareAndSet(false, true)) {
                            val hooksText = hookedLabels.sorted().joinToString(", ").ifEmpty { "none" }
                            val msg = toastConfig.message
                                .replace("{hooks}", hooksText)
                                .replace("{pkg}", processLabel)
                                .replace("{count}", hookedLabels.size.toString())
                            val duration = if (toastConfig.longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(activity, msg, duration).show()
                            }
                        }
                    }
                    result
                }
        }.onFailure { err ->
            emitLog(Log.ERROR, "Failed to hook Activity.onResume", err)
        }
    }

    private fun hookAimSliders() {
        runCatching {
            val inflate = LayoutInflater::class.java.getDeclaredMethod(
                "inflate",
                XmlPullParser::class.java,
                ViewGroup::class.java,
                Boolean::class.javaPrimitiveType
            )
            hook(inflate)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val depth = inflateDepth.get() ?: 0
                    inflateDepth.set(depth + 1)
                    val result = try {
                        chain.proceed() as? View
                    } finally {
                        if (depth == 0) inflateDepth.remove() else inflateDepth.set(depth)
                    }
                    if (depth == 0 && result != null && isHookEnabled(MockRuleStore.HOOK_AIM_SLIDERS)) {
                        applyAimSliderTree(result)
                    }
                    result
                }
        }.onFailure { err ->
            emitLog(Log.WARN, "LayoutInflater.inflate hook skipped", err)
        }

        runCatching {
            val setMax = ProgressBar::class.java.getDeclaredMethod("setMax", Int::class.javaPrimitiveType)
            hook(setMax)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    if (inSliderGuard.get() == true || !isHookEnabled(MockRuleStore.HOOK_AIM_SLIDERS)) {
                        return@intercept chain.proceed()
                    }
                    val pb = chain.thisObject as? ProgressBar ?: return@intercept chain.proceed()
                    val spec = resolveSliderSpecBySeekBarId(pb) ?: return@intercept chain.proceed()
                    val requested = chain.args.getOrNull(0) as? Int ?: return@intercept chain.proceed()
                    if (requested == spec.newMax) {
                        return@intercept chain.proceed()
                    }
                    withSliderGuard {
                        pb.max = spec.newMax
                    }
                    null
                }
        }.onFailure { err ->
            emitLog(Log.WARN, "ProgressBar.setMax hook skipped", err)
        }

        val setProgressMethods = listOfNotNull(
            runCatching {
                ProgressBar::class.java.getDeclaredMethod("setProgress", Int::class.javaPrimitiveType)
            }.getOrNull(),
            runCatching {
                ProgressBar::class.java.getDeclaredMethod(
                    "setProgress",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
            }.getOrNull()
        )
        for (method in setProgressMethods) {
            runCatching {
                hook(method)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (inSliderGuard.get() == true || !isHookEnabled(MockRuleStore.HOOK_AIM_SLIDERS)) {
                            return@intercept chain.proceed()
                        }
                        val pb = chain.thisObject as? ProgressBar ?: return@intercept chain.proceed()
                        val spec = resolveSliderSpecBySeekBarId(pb) ?: return@intercept chain.proceed()
                        val requested = chain.args.getOrNull(0) as? Int ?: return@intercept chain.proceed()
                        if (requested == spec.origDefault && appliedSetProgressOnce.add(pb)) {
                            withSliderGuard {
                                if (pb.max != spec.newMax) {
                                    pb.max = spec.newMax
                                }
                                pb.progress = spec.newDefault
                            }
                            return@intercept null
                        }
                        chain.proceed()
                    }
            }.onFailure { err ->
                emitLog(Log.WARN, "ProgressBar.setProgress hook skipped", err)
            }
        }
    }

    private inline fun withSliderGuard(block: () -> Unit) {
        inSliderGuard.set(true)
        try {
            block()
        } finally {
            inSliderGuard.remove()
        }
    }

    private fun getSliderResIds(view: View): SliderResIds {
        val res = view.resources ?: return SliderResIds(0, 0, 0, 0)
        val resKey = System.identityHashCode(res)
        sliderIdsByRes[resKey]?.let { return it }

        val candidates = LinkedHashSet<String>().apply {
            view.context?.packageName?.takeIf { it.isNotBlank() && it != "android" }?.let(::add)
            if (processLabel.isNotBlank() && processLabel != "unknown") add(processLabel)
            val id = view.id
            if (id > 0 && (id ushr 24) >= 0x70) {
                runCatching { res.getResourcePackageName(id) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::add)
            }
        }
        var computed = SliderResIds(0, 0, 0, 0)
        for (pkg in candidates) {
            val probe = SliderResIds(
                aimRange = res.getIdentifier("aim_range", "id", pkg),
                valueRange = res.getIdentifier("ValueRange", "id", pkg),
                aimDistance = res.getIdentifier("aim_distance", "id", pkg),
                valueDistance = res.getIdentifier("ValueDistance", "id", pkg)
            )
            if (probe.hasAny) {
                computed = probe
                break
            }
        }
        if (sliderIdsByRes.size < 32 && (computed.hasAny || processLabel != "unknown")) {
            sliderIdsByRes.putIfAbsent(resKey, computed)
        }
        return computed
    }

    private fun resolveSliderSpecBySeekBarId(view: View): SliderOverrideSpec? {
        val id = view.id
        if (id == View.NO_ID) return null
        val ids = getSliderResIds(view)
        if (!ids.hasAny) return null
        return when (id) {
            ids.aimRange -> SLIDER_SPECS[0]
            ids.aimDistance -> SLIDER_SPECS[1]
            else -> null
        }
    }

    private fun applyAimSliderTree(root: View) {
        var lastRes = root.resources ?: return
        var ids = getSliderResIds(root)
        if (!ids.hasAny && root !is ViewGroup) return

        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            val curRes = view.resources
            if (curRes != null && curRes !== lastRes) {
                lastRes = curRes
                ids = getSliderResIds(view)
            }
            val id = view.id
            if (id != View.NO_ID && ids.hasAny) {
                when (id) {
                    ids.aimRange -> (view as? ProgressBar)?.let { applySeekBarOverride(it, SLIDER_SPECS[0]) }
                    ids.aimDistance -> (view as? ProgressBar)?.let { applySeekBarOverride(it, SLIDER_SPECS[1]) }
                    ids.valueRange -> (view as? TextView)?.let { applyLabelOverride(it, SLIDER_SPECS[0]) }
                    ids.valueDistance -> (view as? TextView)?.let { applyLabelOverride(it, SLIDER_SPECS[1]) }
                }
            }
            if (view is ViewGroup && (ids.hasAny || view === root)) {
                for (i in 0 until view.childCount) {
                    queue.add(view.getChildAt(i))
                }
            }
        }
    }

    private fun applySeekBarOverride(pb: ProgressBar, spec: SliderOverrideSpec) {
        withSliderGuard {
            if (pb.max != spec.newMax) {
                pb.max = spec.newMax
            }
            if (appliedSliderViews.add(pb)) {
                pb.progress = spec.newDefault
            }
        }
        hookedLabels.add("aim:sliders")
        if (loggedSliders.add(spec.seekBarIdName)) {
            emitLog(
                Log.INFO,
                "UI override ${spec.seekBarIdName}: max=${spec.newMax}, default=${spec.newDefault}"
            )
        }
    }

    private fun applyLabelOverride(tv: TextView, spec: SliderOverrideSpec) {
        if (appliedSliderViews.add(tv)) {
            val current = tv.text?.toString()?.trim().orEmpty()
            if (current.isEmpty() || current == spec.origDefault.toString()) {
                tv.text = spec.newDefault.toString()
            }
        }
    }

    private fun captureContext(context: Context) {
        if (appContext != null) return
        val resolved = context.applicationContext ?: context
        appContext = resolved
        runCatching {
            if (nativeLoaded.get() && nativeIsReady()) {
                val baseDir = resolved.getExternalFilesDir(null) ?: resolved.filesDir
                val dumpDir = File(baseDir, "ue4_dump")
                if (!dumpDir.exists()) dumpDir.mkdirs()
                nativeSetDumpDir(dumpDir.absolutePath)
            }
        }
        flushLogsAsync()
        loadEnabledCustomLibs(resolved)
    }

    private fun loadEnabledCustomLibs(ctx: Context) {
        val libs = customLibs
        if (libs.isEmpty()) return
        if (!nativeLoaded.get()) return
        val cachePath = runCatching { (ctx.codeCacheDir ?: ctx.cacheDir)?.absolutePath.orEmpty() }
            .getOrDefault("")
        for (lib in libs) {
            if (!lib.enabled) continue
            if (!loadedCustomLibIds.add(lib.id)) continue
            val status = runCatching {
                when (lib.sourceType) {
                    CustomLibStore.SourceType.IMPORTED -> {
                        val uri = Uri.parse(
                            "content://dev.zyphernc.module.logs/${LogProvider.PATH_CUSTOM_LIB}/${lib.id}"
                        )
                        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                            nativeLoadCustomLib(lib.id, pfd.fd, "", cachePath)
                        } ?: "err:open_fd_null"
                    }
                    CustomLibStore.SourceType.PATH -> {
                        nativeLoadCustomLib(lib.id, -1, lib.diskPath, cachePath)
                    }
                }
            }.getOrElse { err -> "err:${err.javaClass.simpleName}" }

            when {
                status.startsWith("ok:") -> {
                    emitLog(Log.INFO, "Custom lib ${lib.name} loaded ($status)", category = LogStore.CAT_LIBS)
                }
                !status.startsWith("skip:") -> {
                    emitLog(Log.WARN, "Custom lib ${lib.name} failed ($status)", category = LogStore.CAT_LIBS)
                }
            }
        }
    }

    private fun tryHookAll(classLoader: ClassLoader?, reportMiss: Boolean) {
        if (classLoader == null) return
        for (spec in SPECS) {
            tryHookSpec(classLoader, spec, reportMiss)
        }
        tryHookEspDrawLine(classLoader)
    }

    private fun tryHookEspDrawLine(classLoader: ClassLoader) {
        runCatching {
            val clazz = Class.forName("com.gService.ESPView", false, classLoader)
            val method = clazz.declaredMethods.firstOrNull {
                it.name == "DrawLine" && it.parameterCount == 10
            } ?: return
            val key = "${System.identityHashCode(clazz)}:$method"
            if (!hookedMethodKeys.add(key)) return

            hook(method)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val args = chain.args
                    if (args.size == 10 &&
                        (args[2] as? Int) == 0 &&
                        (args[3] as? Int) == 0 &&
                        (args[4] as? Int) == 0
                    ) {
                        val state = if (nativeLoaded.get() && nativeIsReady()) nativeGetNextLineState() else 0
                        val updated = args.toTypedArray()
                        when (state) {
                            1 -> {
                                updated[2] = 0
                                updated[3] = 255
                                updated[4] = 0
                            }
                            2 -> {
                                updated[2] = 0
                                updated[3] = 0
                                updated[4] = 0
                            }
                            else -> {
                                updated[2] = 255
                                updated[3] = 0
                                updated[4] = 0
                            }
                        }
                        (updated[5] as? Float)?.let { updated[5] = it + 1.0f }
                        return@intercept chain.proceed(updated)
                    }
                    chain.proceed()
                }
            emitLog(Log.INFO, "Hooked com.gService.ESPView#DrawLine (visibility color)")
            dumpWeaponTableOnce(clazz)
        }
    }

    private fun dumpWeaponTableOnce(espViewClass: Class<*>) {
        val ctx = appContext ?: return
        runCatching {
            val baseDir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val dumpDir = File(baseDir, "ue4_dump")
            if (!dumpDir.exists()) dumpDir.mkdirs()
            val outFile = File(dumpDir, "weapons_table.txt")
            if (outFile.exists() && outFile.length() > 0L) return

            val ctor = espViewClass.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
            val instance = ctor.newInstance(ctx)
            val getWep = espViewClass.getDeclaredMethod("getWeapon", Int::class.javaPrimitiveType).apply {
                isAccessible = true
            }
            val sb = StringBuilder()
            for (id in 101000..108200) {
                val name = getWep.invoke(instance, id) as? String
                if (!name.isNullOrBlank()) {
                    sb.append(id).append('\t').append(name).append('\n')
                }
            }
            if (sb.isNotEmpty()) {
                outFile.writeText(sb.toString())
                emitLog(Log.INFO, "Weapon table dumped: ${outFile.absolutePath}")
            }
        }
    }

    private fun tryHookSpec(classLoader: ClassLoader, spec: HookSpec, reportMiss: Boolean) {
        runCatching {
            val clazz = Class.forName(spec.className, false, classLoader)
            val targets = clazz.declaredMethods.filter { method ->
                method.name == spec.methodName &&
                    (spec.paramCount == null || method.parameterCount == spec.paramCount)
            }
            if (targets.isEmpty()) {
                val available = clazz.declaredMethods.joinToString(", ") { it.name }
                emitLog(Log.WARN, "${spec.className} found without ${spec.methodName}; methods=[$available]")
                return
            }

            var newHooks = 0
            for (method in targets) {
                val key = "${System.identityHashCode(clazz)}:$method"
                if (!hookedMethodKeys.add(key)) continue

                val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                    method.returnType == java.lang.Boolean::class.java
                val sig = method.parameterTypes.joinToString(", ") { it.simpleName }
                val isNative = Modifier.isNative(method.modifiers)
                hook(method)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (!isHookEnabled(spec.label)) {
                            return@intercept chain.proceed()
                        }
                        val argsText = runCatching { chain.args.joinToString(", ") }.getOrElse { "?" }
                        val resultValue = if (spec.writeSessionOnCall) {
                            writeNativeSession(chain.args.getOrNull(0)?.toString(), chain.thisObject)
                        } else {
                            emitLog(Log.INFO, "CALL ${spec.label}($argsText) -> true")
                            true
                        }
                        if (returnsBoolean) resultValue else null
                    }
                newHooks++
                emitLog(
                    Log.INFO,
                    "Hooked ${spec.className}#${spec.methodName}($sig) -> ${method.returnType.simpleName} [native=$isNative, cl=${System.identityHashCode(clazz.classLoader)}]"
                )
            }

            if (newHooks > 0) {
                deoptimizeCallers(clazz)
                hookedLabels.add(spec.label)
            }
        }.onFailure { err ->
            if (err is ClassNotFoundException) {
                if (reportMiss && missLogged.add(spec.label)) {
                    emitLog(
                        Log.WARN,
                        "${spec.className} not in initial ${classLoader.javaClass.simpleName}; watching loaders"
                    )
                }
            } else {
                emitLog(Log.ERROR, "Failed to hook ${spec.className}#${spec.methodName}", err)
            }
        }
    }

    private fun writeNativeSession(abc: String?, thiz: Any?): Boolean {
        return runCatching {
            val ctx = (thiz as? Context) ?: appContext
            val filesDir = ctx?.filesDir ?: File("/data/data/$processLabel/files")
            filesDir.parentFile?.mkdirs()
            filesDir.mkdirs()

            val outFile = File(filesDir, SESSION_FILE_NAME)
            FileOutputStream(outFile).use { stream ->
                stream.write(SESSION_MAGIC)
                stream.flush()
            }
            Os.chmod(outFile.absolutePath, 0x180)
            emitLog(Log.INFO, "CALL manualMode($abc) -> wrote ${outFile.absolutePath} (4B, 0600) -> true")
            true
        }.getOrElse { err ->
            emitLog(Log.ERROR, "CALL manualMode($abc) failed", err)
            false
        }
    }

    private fun deoptimizeCallers(clazz: Class<*>) {
        if (!deoptimizedClasses.add(System.identityHashCode(clazz))) return
        val hookedNames = SPECS.mapTo(HashSet()) { it.methodName }
        for (m in clazz.declaredMethods) {
            if (m.name in hookedNames) continue
            val mods = m.modifiers
            if (Modifier.isAbstract(mods) || Modifier.isNative(mods)) continue
            runCatching { deoptimize(m) }
        }
        for (c in clazz.declaredConstructors) {
            runCatching { deoptimize(c) }
        }
    }

    private fun emitLog(
        priority: Int,
        message: String,
        err: Throwable? = null,
        category: String = LogStore.inferCategory(message)
    ) {
        val allowed = logConfig.allows(category)
        if (allowed || priority == Log.ERROR) {
            if (err != null) {
                log(priority, TAG, message, err)
            } else {
                log(priority, TAG, message)
            }
        }
        if (!allowed) return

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
                message = fullMsg,
                category = category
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
