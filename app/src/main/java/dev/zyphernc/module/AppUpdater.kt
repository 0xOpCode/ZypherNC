package dev.zyphernc.module

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/0xOpCode/ZypherNC/releases/latest"

    data class ReleaseAsset(
        val versionName: String,
        val assetName: String,
        val downloadUrl: String,
        val notes: String
    )

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseAsset) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    fun checkLatestRelease(): CheckResult {
        return runCatching {
            val conn = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "ZypherNC/${BuildConfig.VERSION_NAME}")
            }
            try {
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return CheckResult.UpToDate(BuildConfig.VERSION_NAME)
                }
                if (code !in 200..299) {
                    return CheckResult.Error("GitHub API HTTP $code")
                }
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val tag = json.optString("tag_name", "").trim()
                val remoteVersion = tag.removePrefix("v")
                if (remoteVersion.isEmpty()) {
                    return CheckResult.UpToDate(BuildConfig.VERSION_NAME)
                }
                if (compareVersions(remoteVersion, BuildConfig.VERSION_NAME) <= 0) {
                    return CheckResult.UpToDate(BuildConfig.VERSION_NAME)
                }

                val assets = json.optJSONArray("assets")
                    ?: return CheckResult.Error("No assets in release $tag")
                var chosenUrl: String? = null
                var chosenName: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "")
                    if (name.endsWith("-release.apk") && url.isNotEmpty()) {
                        chosenName = name
                        chosenUrl = url
                        break
                    }
                    if (chosenUrl == null && name.endsWith(".apk") && !name.contains("debug") && url.isNotEmpty()) {
                        chosenName = name
                        chosenUrl = url
                    }
                }
                if (chosenUrl == null || chosenName == null) {
                    return CheckResult.Error("Release APK asset missing for $tag")
                }
                CheckResult.UpdateAvailable(
                    ReleaseAsset(
                        versionName = remoteVersion,
                        assetName = chosenName,
                        downloadUrl = chosenUrl,
                        notes = json.optString("body", "")
                    )
                )
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            CheckResult.Error(err.message ?: "Update check failed")
        }
    }

    fun downloadApk(
        context: Context,
        downloadUrl: String,
        onProgress: (percent: Int) -> Unit
    ): Result<File> = runCatching {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "zyphernc-update.apk")
        if (apkFile.exists()) apkFile.delete()

        val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "ZypherNC/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("Download failed with HTTP $code")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                FileOutputStream(apkFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPercent) {
                                lastPercent = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            apkFile
        } finally {
            conn.disconnect()
        }
    }

    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
