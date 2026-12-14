package dev.zyphernc.module

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

object LogStore {
    private const val FILE_NAME = "zyphernc_logs.jsonl"
    private const val MAX_ENTRIES = 500
    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    const val CAT_JAVA = "java"
    const val CAT_NATIVE = "native"
    const val CAT_HTTP_MOCK = "http_mock"
    const val CAT_HTTP_RAW = "http_all"
    const val CAT_LIBS = "libs"
    const val CAT_SERVICE = "service"

    data class Entry(
        val timestamp: Long,
        val level: String,
        val process: String,
        val message: String,
        val category: String = inferCategory(message)
    )

    fun inferCategory(message: String): String = when {
        message.startsWith("MOCK ") || message.contains("HTTP mock rules") -> CAT_HTTP_MOCK
        message.startsWith("HTTP ") -> CAT_HTTP_RAW
        message.startsWith("Lib dir") || message.startsWith("APK lib") || message.startsWith("No .so libs") -> CAT_LIBS
        message.startsWith("native_init") || message.startsWith("Scanning ELF") ||
            message.startsWith("Hooked native") || message.startsWith("Failed native") ||
            message.startsWith("CALL isValid") || message.startsWith("Native engine") ||
            message.startsWith("Hook slot") -> CAT_NATIVE
        message.startsWith("Service bound") || message.startsWith("Xposed service") -> CAT_SERVICE
        else -> CAT_JAVA
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun appendBatch(context: Context, entries: List<Entry>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            val file = File(context.cacheDir, FILE_NAME)
            val existing = readLocked(file)
            val merged = (existing + entries).takeLast(MAX_ENTRIES)
            writeLocked(file, merged)
        }
        listeners.forEach { it() }
    }

    fun readAll(context: Context): List<Entry> = synchronized(lock) {
        readLocked(File(context.cacheDir, FILE_NAME)).asReversed()
    }

    fun clear(context: Context) {
        synchronized(lock) {
            val file = File(context.cacheDir, FILE_NAME)
            if (file.exists()) file.delete()
        }
        listeners.forEach { it() }
    }

    private fun readLocked(file: File): List<Entry> {
        if (!file.exists()) return emptyList()
        val list = ArrayList<Entry>()
        file.forEachLine { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEachLine
            runCatching {
                val obj = JSONObject(trimmed)
                val msg = obj.optString("msg", "")
                val cat = obj.optString("cat", "").ifBlank { inferCategory(msg) }
                list.add(
                    Entry(
                        timestamp = obj.optLong("ts", 0L),
                        level = obj.optString("lvl", "I"),
                        process = obj.optString("proc", "unknown"),
                        message = msg,
                        category = cat
                    )
                )
            }
        }
        return list
    }

    private fun writeLocked(file: File, entries: List<Entry>) {
        file.parentFile?.mkdirs()
        val content = buildString {
            for (e in entries) {
                val obj = JSONObject().apply {
                    put("ts", e.timestamp)
                    put("lvl", e.level)
                    put("proc", e.process)
                    put("msg", e.message)
                    put("cat", e.category)
                }
                append(obj.toString())
                append('\n')
            }
        }
        file.writeText(content)
    }

    fun encodeBatchJson(entries: List<Entry>): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("ts", e.timestamp)
                    put("lvl", e.level)
                    put("proc", e.process)
                    put("msg", e.message)
                    put("cat", e.category)
                }
            )
        }
        return arr.toString()
    }

    fun decodeBatchJson(raw: String): List<Entry> {
        val arr = JSONArray(raw)
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val msg = obj.optString("msg", "")
            val cat = obj.optString("cat", "").ifBlank { inferCategory(msg) }
            out.add(
                Entry(
                    timestamp = obj.optLong("ts", System.currentTimeMillis()),
                    level = obj.optString("lvl", "I"),
                    process = obj.optString("proc", "unknown"),
                    message = msg,
                    category = cat
                )
            )
        }
        return out
    }
}
