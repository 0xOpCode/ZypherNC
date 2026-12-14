package dev.zyphernc.module

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object MockRuleStore {
    const val REMOTE_PREFS_GROUP = "zypher_rules"
    const val KEY_RULES_JSON = "rules_json"
    const val KEY_LOG_CONFIG_JSON = "log_config_json"
    private const val LOCAL_PREFS_NAME = "zypher_rules_local"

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

    data class Rule(
        val id: String,
        val enabled: Boolean,
        val urlPattern: String,
        val statusCode: Int,
        val contentType: String,
        val responseBody: String
    )

    data class LogConfig(
        val enabled: Boolean = true,
        val categories: Set<String> = DEFAULT_CATEGORIES
    ) {
        fun allows(category: String): Boolean = enabled && category in categories
    }

    fun load(context: Context, service: XposedService?): List<Rule> {
        val raw = loadRaw(context, service, KEY_RULES_JSON, "[]")
        return decode(raw)
    }

    fun save(context: Context, service: XposedService?, rules: List<Rule>): Boolean {
        return saveRaw(context, service, KEY_RULES_JSON, encode(rules))
    }

    fun loadLogConfig(context: Context, service: XposedService?): LogConfig {
        val raw = loadRaw(context, service, KEY_LOG_CONFIG_JSON, "")
        return decodeLogConfig(raw)
    }

    fun saveLogConfig(context: Context, service: XposedService?, config: LogConfig): Boolean {
        return saveRaw(context, service, KEY_LOG_CONFIG_JSON, encodeLogConfig(config))
    }

    fun newId(): String = UUID.randomUUID().toString().take(8)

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
        for (cat in config.categories) {
            arr.put(cat)
        }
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
                list.add(
                    Rule(
                        id = obj.optString("id", newId()),
                        enabled = obj.optBoolean("enabled", true),
                        urlPattern = pattern,
                        statusCode = obj.optInt("statusCode", 200).coerceIn(100, 599),
                        contentType = obj.optString("contentType", "application/json").ifBlank { "application/json" },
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
            arr.put(
                JSONObject().apply {
                    put("id", rule.id)
                    put("enabled", rule.enabled)
                    put("urlPattern", rule.urlPattern)
                    put("statusCode", rule.statusCode)
                    put("contentType", rule.contentType)
                    put("responseBody", rule.responseBody)
                }
            )
        }
        return arr.toString()
    }

    fun findMatch(rules: List<Rule>, url: String): Rule? {
        if (url.isEmpty()) return null
        for (rule in rules) {
            if (!rule.enabled) continue
            if (matchesPattern(rule.urlPattern, url)) return rule
        }
        return null
    }

    private fun matchesPattern(pattern: String, url: String): Boolean {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return false
        if (!trimmed.contains('*')) {
            return url.contains(trimmed, ignoreCase = true)
        }
        val regexStr = buildString {
            append('^')
            for (ch in trimmed) {
                when (ch) {
                    '*' -> append(".*")
                    else -> append(Regex.escape(ch.toString()))
                }
            }
            append('$')
        }
        return Regex(regexStr, RegexOption.IGNORE_CASE).matches(url)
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
                if (service != null) {
                    writeRemote(service, key, localRaw)
                }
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
