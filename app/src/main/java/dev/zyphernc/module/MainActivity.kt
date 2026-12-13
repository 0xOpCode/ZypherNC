package dev.zyphernc.module

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import io.github.libxposed.service.XposedService

class MainActivity : Activity(), App.ServiceStateListener {
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusView = TextView(this).apply {
            textSize = 16f
            setPadding(48, 64, 48, 48)
            text = "Waiting for Xposed service..."
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusView)
        }
        setContentView(container)
    }

    override fun onStart() {
        super.onStart()
        App.addServiceListener(this)
    }

    override fun onStop() {
        App.removeServiceListener(this)
        super.onStop()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread {
            statusView.text = if (service == null) {
                "ZypherNC\n\nModule inactive. Enable ZypherNC in Vector Manager."
            } else {
                buildString {
                    appendLine("ZypherNC")
                    appendLine()
                    appendLine("Status: Active")
                    appendLine("Framework: ${service.frameworkName} ${service.frameworkVersion} (${service.frameworkVersionCode})")
                    appendLine("API: ${service.apiVersion}")
                    appendLine("Scope: ${service.scope.ifEmpty { listOf("None selected") }}")
                }
            }
        }
    }
}
