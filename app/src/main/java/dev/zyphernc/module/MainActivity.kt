package dev.zyphernc.module

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.libxposed.service.XposedService
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity(), App.ServiceStateListener {
    private lateinit var statusView: TextView
    private lateinit var updateStatusView: TextView
    private lateinit var checkButton: Button
    private lateinit var installButton: Button

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var pendingRelease: AppUpdater.ReleaseAsset? = null
    private var downloadedApk: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val bg = Color.parseColor("#121024")
        val cardText = Color.parseColor("#EAE6FF")
        val mutedText = Color.parseColor("#A7A0C8")
        val gold = Color.parseColor("#F5C563")
        val darkInk = Color.parseColor("#121024")

        val titleView = TextView(this).apply {
            text = "ZypherNC"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(gold)
        }

        val versionView = TextView(this).apply {
            text = "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            textSize = 14f
            setTextColor(mutedText)
            setPadding(0, 8, 0, 32)
        }

        statusView = TextView(this).apply {
            textSize = 15f
            setTextColor(cardText)
            text = "Waiting for Xposed service..."
            setPadding(0, 0, 0, 36)
        }

        updateStatusView = TextView(this).apply {
            textSize = 14f
            setTextColor(mutedText)
            text = "Checking GitHub releases..."
            setPadding(0, 0, 0, 20)
        }

        checkButton = Button(this).apply {
            text = "Check for Updates"
            setBackgroundColor(Color.parseColor("#252046"))
            setTextColor(cardText)
            setOnClickListener { runUpdateCheck() }
        }

        installButton = Button(this).apply {
            text = "Download & Install Update"
            visibility = View.GONE
            setBackgroundColor(gold)
            setTextColor(darkInk)
            setOnClickListener { handleInstallClick() }
        }

        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = 16
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 72, 56, 56)
            addView(titleView)
            addView(versionView)
            addView(statusView)
            addView(updateStatusView)
            addView(checkButton, btnParams)
            addView(installButton, btnParams)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(content)
        }

        setContentView(scroll)
        runUpdateCheck()
    }

    override fun onStart() {
        super.onStart()
        App.addServiceListener(this)
    }

    override fun onResume() {
        super.onResume()
        val apk = downloadedApk
        if (apk != null && apk.exists() && AppUpdater.canInstallPackages(this)) {
            downloadedApk = null
            AppUpdater.launchApkInstaller(this, apk)
        }
    }

    override fun onStop() {
        App.removeServiceListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread {
            statusView.text = if (service == null) {
                "Module inactive. Enable ZypherNC in Vector Manager."
            } else {
                buildString {
                    appendLine("Module: Active")
                    appendLine("Framework: ${service.frameworkName} ${service.frameworkVersion} (${service.frameworkVersionCode})")
                    appendLine("API Level: ${service.apiVersion}")
                    append("Scope: ${service.scope.ifEmpty { listOf("None selected") }}")
                }
            }
        }
    }

    private fun runUpdateCheck() {
        checkButton.isEnabled = false
        updateStatusView.text = "Checking GitHub releases..."
        ioExecutor.execute {
            val result = AppUpdater.checkLatestRelease()
            runOnUiThread {
                checkButton.isEnabled = true
                when (result) {
                    is AppUpdater.CheckResult.UpdateAvailable -> {
                        pendingRelease = result.release
                        updateStatusView.text =
                            "Update ready: v${result.release.versionName} (${result.release.assetName})"
                        installButton.visibility = View.VISIBLE
                        installButton.isEnabled = true
                        installButton.text = "Download & Install v${result.release.versionName}"
                    }
                    is AppUpdater.CheckResult.UpToDate -> {
                        pendingRelease = null
                        installButton.visibility = View.GONE
                        updateStatusView.text = "Up to date (v${result.currentVersion})"
                    }
                    is AppUpdater.CheckResult.Error -> {
                        updateStatusView.text = "Update check failed: ${result.message}"
                    }
                }
            }
        }
    }

    private fun handleInstallClick() {
        val release = pendingRelease ?: return
        checkButton.isEnabled = false
        installButton.isEnabled = false
        updateStatusView.text = "Downloading ${release.assetName}..."

        ioExecutor.execute {
            val downloadResult = AppUpdater.downloadApk(this, release.downloadUrl) { pct ->
                runOnUiThread {
                    updateStatusView.text = "Downloading ${release.assetName}: $pct%"
                }
            }
            runOnUiThread {
                checkButton.isEnabled = true
                installButton.isEnabled = true
                downloadResult.onSuccess { apkFile ->
                    if (AppUpdater.canInstallPackages(this)) {
                        updateStatusView.text = "Launching installer for v${release.versionName}"
                        AppUpdater.launchApkInstaller(this, apkFile)
                    } else {
                        downloadedApk = apkFile
                        updateStatusView.text =
                            "Grant install permission for ZypherNC, then return to install."
                        AppUpdater.openInstallPermissionSettings(this)
                    }
                }.onFailure { err ->
                    updateStatusView.text = "Download failed: ${err.message}"
                }
            }
        }
    }
}
