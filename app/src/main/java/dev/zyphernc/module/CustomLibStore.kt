package dev.zyphernc.module

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.libxposed.service.XposedService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

object CustomLibStore {
    const val KEY_CUSTOM_LIBS_JSON = "custom_libs_json"
    private const val STORE_DIR = "custom_libs"
    private const val LOCAL_PREFS_NAME = "zypher_custom_libs_local"

    enum class SourceType(val label: String) {
        IMPORTED("Vault ELF"),
        PATH("Disk Path");

        companion object {
            fun fromName(raw: String?): SourceType =
                entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: IMPORTED
        }
    }

    data class CustomLib(
        val id: String,
        val name: String,
        val enabled: Boolean = true,
        val sourceType: SourceType = SourceType.IMPORTED,
        val diskPath: String = "",
        val elfClass: String = "ELF",
        val sizeBytes: Long = 0L
    )

    fun load(context: Context, service: XposedService?): List<CustomLib> {
        val local = context.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_LIBS_JSON, null)
        val remote = runCatching {
            service?.getRemotePreferences(MockRuleStore.REMOTE_PREFS_GROUP)
                ?.getString(KEY_CUSTOM_LIBS_JSON, null)
        }.getOrNull()
        val chosen = when {
            !remote.isNullOrBlank() && remote != "[]" -> remote
            !local.isNullOrBlank() -> local
            else -> "[]"
        }
        return decode(chosen)
    }

    fun save(context: Context, service: XposedService?, libs: List<CustomLib>): Boolean {
        val raw = encode(libs)
        context.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_LIBS_JSON, raw)
            .apply()
        return runCatching {
            val prefs = service?.getRemotePreferences(MockRuleStore.REMOTE_PREFS_GROUP)
                ?: return false
            prefs.edit().putString(KEY_CUSTOM_LIBS_JSON, raw).commit()
        }.getOrDefault(false)
    }

    fun encode(libs: List<CustomLib>): String {
        val arr = JSONArray()
        for (lib in libs) {
            arr.put(
                JSONObject().apply {
                    put("id", lib.id)
                    put("name", lib.name)
                    put("enabled", lib.enabled)
                    put("sourceType", lib.sourceType.name)
                    put("diskPath", lib.diskPath)
                    put("elfClass", lib.elfClass)
                    put("sizeBytes", lib.sizeBytes)
                }
            )
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<CustomLib> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = sanitizeId(obj.optString("id", ""))
                    if (id.isEmpty()) continue
                    val name = obj.optString("name", "").trim().ifEmpty { "custom_$id.so" }
                    add(
                        CustomLib(
                            id = id,
                            name = name,
                            enabled = obj.optBoolean("enabled", true),
                            sourceType = SourceType.fromName(obj.optString("sourceType", null)),
                            diskPath = obj.optString("diskPath", "").trim(),
                            elfClass = obj.optString("elfClass", "ELF"),
                            sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun importFromUri(context: Context, uri: Uri): CustomLib {
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        val displayName = queryFileName(context, uri)
            ?.substringAfterLast('/')
            ?.ifBlank { null }
            ?: "libcustom_$id.so"

        val dir = File(context.filesDir, STORE_DIR).apply { mkdirs() }
        val dst = File(dir, "$id.so")

        var totalBytes = 0L
        val header = ByteArray(5)
        var headerRead = 0

        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dst).use { out ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (headerRead < header.size) {
                        val take = minOf(n, header.size - headerRead)
                        System.arraycopy(buf, 0, header, headerRead, take)
                        headerRead += take
                    }
                    out.write(buf, 0, n)
                    totalBytes += n
                }
                out.flush()
            }
        } ?: throw IllegalStateException("Unable to open selected file")

        val validElf = headerRead >= 5 &&
            header[0] == 0x7F.toByte() &&
            header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() &&
            header[3] == 'F'.code.toByte()
        if (!validElf) {
            dst.delete()
            throw IllegalArgumentException("Selected file is not a valid ELF binary")
        }

        val elfClass = when (header[4].toInt()) {
            2 -> "ELF64"
            1 -> "ELF32"
            else -> "ELF"
        }

        return CustomLib(
            id = id,
            name = displayName,
            enabled = true,
            sourceType = SourceType.IMPORTED,
            diskPath = "",
            elfClass = elfClass,
            sizeBytes = totalBytes
        )
    }

    fun createPathEntry(rawPath: String, customAlias: String): CustomLib {
        val cleaned = rawPath.trim()
        require(cleaned.startsWith("/")) { "Enter an absolute .so path starting with /" }
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        val fallbackName = cleaned.substringAfterLast('/').ifBlank { "external_$id.so" }
        val alias = customAlias.trim().ifEmpty { fallbackName }
        return CustomLib(
            id = id,
            name = alias,
            enabled = true,
            sourceType = SourceType.PATH,
            diskPath = cleaned,
            elfClass = "PATH",
            sizeBytes = 0L
        )
    }

    fun deleteStoredFile(context: Context, lib: CustomLib) {
        if (lib.sourceType != SourceType.IMPORTED) return
        resolveStoredFile(context, lib.id)?.delete()
    }

    fun resolveStoredFile(context: Context, id: String): File? {
        val safe = sanitizeId(id)
        if (safe.isEmpty()) return null
        return File(File(context.filesDir, STORE_DIR), "$safe.so")
    }

    fun sanitizeId(raw: String): String =
        raw.filter { it.isLetterOrDigit() || it == '_' || it == '-' }

    private fun queryFileName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull() ?: uri.lastPathSegment
    }
}
