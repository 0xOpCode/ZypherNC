package dev.zyphernc.module

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedHashMap
import java.util.UUID

object MockRuleStore {
    const val REMOTE_PREFS_GROUP = "zypher_rules"
    const val KEY_RULES_JSON = "rules_json"
    const val KEY_LOG_CONFIG_JSON = "log_config_json"
    const val KEY_TOAST_CONFIG_JSON = "toast_config_json"
    const val KEY_HOOK_TOGGLES_JSON = "hook_toggles_json"
    private const val LOCAL_PREFS_NAME = "zypher_rules_local"

    const val HOOK_VERIFY_PAYLOAD = "verifyPayload"
    const val HOOK_VERIFY_APK = "verifyApk"
    const val HOOK_VERIFY_DEX = "verifyDex"
    const val HOOK_VERIFY_LIB = "verifyLib"
    const val HOOK_MANUAL_MODE = "manualMode"
    const val HOOK_NATIVE_IS_VALID = "native_isValid"
    const val HOOK_HTTP_MOCK = "http_mock"
    const val HOOK_AIM_SLIDERS = "aim_sliders"

    data class HookMeta(
        val key: String,
        val badge: String,
        val title: String,
        val summary: String
    )

    val ALL_HOOKS: List<HookMeta> = listOf(
        HookMeta(HOOK_VERIFY_PAYLOAD, "JAVA", "NativeCore.verifyPayload", "Returns true on com.gCore.core.NativeCore"),
        HookMeta(HOOK_VERIFY_APK, "JAVA", "MainActivity.verifyApk", "Returns true on com.gLoader.MainActivity"),
        HookMeta(HOOK_VERIFY_DEX, "JAVA", "MainActivity.verifyDex", "Returns true on com.gLoader.MainActivity"),
        HookMeta(HOOK_VERIFY_LIB, "JAVA", "MainActivity.verifyLib", "Returns true on com.gLoader.MainActivity"),
        HookMeta(HOOK_MANUAL_MODE, "JAVA", "MainActivity.manualMode", "Writes native_session.bin (1GOL, 0600) -> true"),
        HookMeta(HOOK_NATIVE_IS_VALID, "NATV", "Native ELF isValid", "Scans scoped .so files and returns true"),
        HookMeta(HOOK_HTTP_MOCK, "HTTP", "URL.openConnection Mock", "Intercepts HTTP/HTTPS using saved rules"),
        HookMeta(HOOK_AIM_SLIDERS, "UI", "Aim Range & Distance", "aim_range: 150/300, aim_distance: 200/500")
    )

    val DEFAULT_CATEGORIES: Set<String> = setOf(
        LogStore.CAT_JAVA,
        LogStore.CAT_NATIVE,
        LogStore.CAT_HTTP_MOCK,
        LogStore.CAT_LIBS,
        LogStore.CAT_SERVICE
    )

    val ALL_CATEGORY_SPECS: List<Triple<String, String, String>> = listOf(
        Triple(LogStore.CAT_JAVA, "Java Hooks", "Lifecycle, verifyPayload/Apk/Dex/Lib, manualMode"),
        Triple(LogStore.CAT_NATIVE, "Native ELF", "native_init, ELF symbol scan, isValid hooks"),
        Triple(LogStore.CAT_HTTP_MOCK, "HTTP Mocks", "Matched URL.openConnection() rule responses"),
        Triple(LogStore.CAT_HTTP_RAW, "HTTP Traffic (Unmatched)", "Log unmatched http/https URLs before sending"),
        Triple(LogStore.CAT_LIBS, "Lib Discovery", "Native library directory count and APK .so scan"),
        Triple(LogStore.CAT_SERVICE, "Service Events", "XposedService binder connect and disconnect")
    )

    enum class MatchMode(val label: String) {
        CONTAINS("Contains"),
        WILDCARD("Wildcard"),
        REGEX("Regex"),
        EXACT("Exact");

        companion object {
            fun fromName(raw: String?): MatchMode =
                entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: CONTAINS
        }
    }

    data class Rule(
        val id: String,
        val enabled: Boolean,
        val urlPattern: String,
        val matchMode: MatchMode = MatchMode.CONTAINS,
        val methodFilter: String = "ANY",
        val statusCode: Int = 200,
        val contentType: String = "application/json",
        val headers: Map<String, String> = emptyMap(),
        val delayMs: Long = 0L,
        val responseBody: String = ""
    )

    data class LogConfig(
        val enabled: Boolean = true,
        val categories: Set<String> = DEFAULT_CATEGORIES
    ) {
        fun allows(category: String): Boolean = enabled && category in categories
    }

    data class ToastConfig(
        val enabled: Boolean = true,
        val message: String = "ZypherNC: Hooked {hooks}",
        val longDuration: Boolean = true
    )

    fun load(context: Context, service: XposedService?): List<Rule> =
        decode(loadRaw(context, service, KEY_RULES_JSON, "[]"))

    fun save(context: Context, service: XposedService?, rules: List<Rule>): Boolean =
        saveRaw(context, service, KEY_RULES_JSON, encode(rules))

    fun loadLogConfig(context: Context, service: XposedService?): LogConfig =
        decodeLogConfig(loadRaw(context, service, KEY_LOG_CONFIG_JSON, ""))

    fun saveLogConfig(context: Context, service: XposedService?, config: LogConfig): Boolean =
        saveRaw(context, service, KEY_LOG_CONFIG_JSON, encodeLogConfig(config))

    fun loadToastConfig(context: Context, service: XposedService?): ToastConfig =
        decodeToastConfig(loadRaw(context, service, KEY_TOAST_CONFIG_JSON, ""))

    fun saveToastConfig(context: Context, service: XposedService?, config: ToastConfig): Boolean =
        saveRaw(context, service, KEY_TOAST_CONFIG_JSON, encodeToastConfig(config))

    fun loadHookToggles(context: Context, service: XposedService?): Map<String, Boolean> =
        decodeHookToggles(loadRaw(context, service, KEY_HOOK_TOGGLES_JSON, ""))

    fun saveHookToggles(context: Context, service: XposedService?, toggles: Map<String, Boolean>): Boolean =
        saveRaw(context, service, KEY_HOOK_TOGGLES_JSON, encodeHookToggles(toggles))

    fun newId(): String = UUID.randomUUID().toString().take(8)

    fun parseHeadersText(raw: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (line in raw.lines()) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val k = line.substring(0, idx).trim()
            val v = line.substring(idx + 1).trim()
            if (k.isNotEmpty()) map[k] = v
        }
        return map
    }

    fun formatHeadersText(headers: Map<String, String>): String =
        headers.entries.joinToString("\n") { (k, v) -> "$k: $v" }

    fun decodeToastConfig(raw: String?): ToastConfig {
        if (raw.isNullOrBlank()) return ToastConfig()
        return runCatching {
            val obj = JSONObject(raw)
            ToastConfig(
                enabled = obj.optBoolean("enabled", true),
                message = obj.optString("message", "ZypherNC: Hooked {hooks}").ifBlank { "ZypherNC: Hooked {hooks}" },
                longDuration = obj.optBoolean("longDuration", true)
            )
        }.getOrElse { ToastConfig() }
    }

    fun encodeToastConfig(config: ToastConfig): String = JSONObject().apply {
        put("enabled", config.enabled)
        put("message", config.message)
        put("longDuration", config.longDuration)
    }.toString()

    fun decodeHookToggles(raw: String?): Map<String, Boolean> {
        val out = LinkedHashMap<String, Boolean>()
        for (meta in ALL_HOOKS) out[meta.key] = true
        if (raw.isNullOrBlank()) return out
        runCatching {
            val obj = JSONObject(raw)
            for (meta in ALL_HOOKS) {
                if (obj.has(meta.key)) {
                    out[meta.key] = obj.optBoolean(meta.key, true)
                }
            }
        }
        return out
    }

    fun encodeHookToggles(toggles: Map<String, Boolean>): String = JSONObject().apply {
        for (meta in ALL_HOOKS) {
            put(meta.key, toggles[meta.key] ?: true)
        }
    }.toString()

    fun decodeLogConfig(raw: String?): LogConfig {
        if (raw.isNullOrBlank()) return LogConfig()
        return runCatching {
            val obj = JSONObject(raw)
            val enabled = obj.optBoolean("enabled", true)
            val arr = obj.optJSONArray("categories")
            val cats = if (arr == null) {
                DEFAULT_CATEGORIES
            } else {
                LinkedHashSet<String>().apply {
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i, "").trim()
                        if (v.isNotEmpty()) add(v)
                    }
                }
            }
            LogConfig(enabled = enabled, categories = cats)
        }.getOrElse { LogConfig() }
    }

    fun encodeLogConfig(config: LogConfig): String {
        val arr = JSONArray()
        for (cat in config.categories) arr.put(cat)
        return JSONObject().apply {
            put("enabled", config.enabled)
            put("categories", arr)
        }.toString()
    }

    fun decode(raw: String?): List<Rule> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<Rule>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val pattern = obj.optString("urlPattern", "").trim()
                if (pattern.isEmpty()) continue
                val mode = if (obj.has("matchMode")) {
                    MatchMode.fromName(obj.optString("matchMode"))
                } else if (pattern.contains('*')) {
                    MatchMode.WILDCARD
                } else {
                    MatchMode.CONTAINS
                }
                val headersMap = LinkedHashMap<String, String>()
                val hObj = obj.optJSONObject("headers")
                if (hObj != null) {
                    val keys = hObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        headersMap[k] = hObj.optString(k, "")
                    }
                }
                list.add(
                    Rule(
                        id = obj.optString("id", newId()),
                        enabled = obj.optBoolean("enabled", true),
                        urlPattern = pattern,
                        matchMode = mode,
                        methodFilter = obj.optString("methodFilter", "ANY").uppercase().ifBlank { "ANY" },
                        statusCode = obj.optInt("statusCode", 200).coerceIn(100, 599),
                        contentType = obj.optString("contentType", "application/json").ifBlank { "application/json" },
                        headers = headersMap,
                        delayMs = obj.optLong("delayMs", 0L).coerceIn(0L, 30_000L),
                        responseBody = obj.optString("responseBody", "")
                    )
                )
            }
            list
        }.getOrElse { emptyList() }
    }

    fun encode(rules: List<Rule>): String {
        val arr = JSONArray()
        for (rule in rules) {
            val hObj = JSONObject()
            for ((k, v) in rule.headers) hObj.put(k, v)
            arr.put(
                JSONObject().apply {
                    put("id", rule.id)
                    put("enabled", rule.enabled)
                    put("urlPattern", rule.urlPattern)
                    put("matchMode", rule.matchMode.name)
                    put("methodFilter", rule.methodFilter)
                    put("statusCode", rule.statusCode)
                    put("contentType", rule.contentType)
                    put("headers", hObj)
                    put("delayMs", rule.delayMs)
                    put("responseBody", rule.responseBody)
                }
            )
        }
        return arr.toString()
    }

    fun findMatches(rules: List<Rule>, url: String): List<Rule> {
        if (url.isEmpty()) return emptyList()
        return rules.filter { it.enabled && matchesRule(it, url) }
    }

    fun matchesRule(rule: Rule, url: String): Boolean {
        val trimmed = rule.urlPattern.trim()
        if (trimmed.isEmpty()) return false
        return when (rule.matchMode) {
            MatchMode.CONTAINS -> url.contains(trimmed, ignoreCase = true)
            MatchMode.EXACT -> url.equals(trimmed, ignoreCase = true)
            MatchMode.WILDCARD -> {
                val regexStr = buildString {
                    append('^')
                    for (ch in trimmed) {
                        if (ch == '*') append(".*") else append(Regex.escape(ch.toString()))
                    }
                    append('$')
                }
                Regex(regexStr, RegexOption.IGNORE_CASE).matches(url)
            }
            MatchMode.REGEX -> runCatching {
                Regex(trimmed, RegexOption.IGNORE_CASE).containsMatchIn(url)
            }.getOrDefault(false)
        }
    }

    private fun loadRaw(
        context: Context,
        service: XposedService?,
        key: String,
        fallback: String
    ): String {
        val remoteRaw = runCatching {
            service?.getRemotePreferences(REMOTE_PREFS_GROUP)?.getString(key, null)
        }.getOrNull()
        val localRaw = context.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(key, null)

        return when {
            !remoteRaw.isNullOrBlank() -> remoteRaw
            !localRaw.isNullOrBlank() -> {
                if (service != null) writeRemote(service, key, localRaw)
                localRaw
            }
            else -> fallback
        }
    }

    private fun saveRaw(
        context: Context,
        service: XposedService?,
        key: String,
        encoded: String
    ): Boolean {
        context.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(key, encoded)
            .apply()
        return writeRemote(service, key, encoded)
    }

    private fun writeRemote(service: XposedService?, key: String, encoded: String): Boolean {
        if (service == null) return false
        return runCatching {
            val prefs: SharedPreferences = service.getRemotePreferences(REMOTE_PREFS_GROUP)
            prefs.edit().putString(key, encoded).apply()
            true
        }.getOrElse { false }
    }
}
