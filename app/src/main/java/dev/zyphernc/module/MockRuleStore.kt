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
    private const val LOCAL_PREFS_NAME = "zypher_rules_local"

    data class Rule(
        val id: String,
        val enabled: Boolean,
        val urlPattern: String,
        val statusCode: Int,
        val contentType: String,
        val responseBody: String
    )

    fun load(context: Context, service: XposedService?): List<Rule> {
        val remoteRaw = runCatching {
            service?.getRemotePreferences(REMOTE_PREFS_GROUP)?.getString(KEY_RULES_JSON, null)
        }.getOrNull()
        val localRaw = context.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RULES_JSON, null)

        val chosen = when {
            !remoteRaw.isNullOrBlank() -> remoteRaw
            !localRaw.isNullOrBlank() -> {
                if (service != null) {
                    writeRemote(service, localRaw)
                }
                localRaw
            }
            else -> "[]"
        }
        return decode(chosen)
    }

    fun save(context: Context, service: XposedService?, rules: List<Rule>): Boolean {
        val encoded = encode(rules)
        context.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RULES_JSON, encoded)
            .apply()
        return writeRemote(service, encoded)
    }

    fun newId(): String = UUID.randomUUID().toString().take(8)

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

    private fun writeRemote(service: XposedService?, encoded: String): Boolean {
        if (service == null) return false
        return runCatching {
            val prefs: SharedPreferences = service.getRemotePreferences(REMOTE_PREFS_GROUP)
            prefs.edit().putString(KEY_RULES_JSON, encoded).apply()
            true
        }.getOrElse { false }
    }
}
