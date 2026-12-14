package dev.zyphernc.module

import android.app.Application
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.Volatile

class App : Application(), XposedServiceHelper.OnServiceListener {
    fun interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    companion object {
        @Volatile
        var service: XposedService? = null
            private set

        private val listeners = CopyOnWriteArraySet<ServiceStateListener>()

        fun addServiceListener(listener: ServiceStateListener) {
            listeners.add(listener)
            listener.onServiceStateChanged(service)
        }

        fun removeServiceListener(listener: ServiceStateListener) {
            listeners.remove(listener)
        }
    }

    override fun onCreate() {
        super.onCreate()
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        Companion.service = service
        MockRuleStore.load(this, service)
        MockRuleStore.loadToastConfig(this, service)
        MockRuleStore.loadHookToggles(this, service)
        CustomLibStore.load(this, service)
        val logCfg = MockRuleStore.loadLogConfig(this, service)
        if (logCfg.allows(LogStore.CAT_SERVICE)) {
            LogStore.appendBatch(
                this,
                listOf(
                    LogStore.Entry(
                        timestamp = System.currentTimeMillis(),
                        level = "I",
                        process = packageName,
                        message = "Service bound: ${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})",
                        category = LogStore.CAT_SERVICE
                    )
                )
            )
        }
        listeners.forEach { it.onServiceStateChanged(service) }
    }

    override fun onServiceDied(service: XposedService) {
        Companion.service = null
        val logCfg = MockRuleStore.loadLogConfig(this, null)
        if (logCfg.allows(LogStore.CAT_SERVICE)) {
            LogStore.appendBatch(
                this,
                listOf(
                    LogStore.Entry(
                        timestamp = System.currentTimeMillis(),
                        level = "W",
                        process = packageName,
                        message = "Xposed service disconnected",
                        category = LogStore.CAT_SERVICE
                    )
                )
            )
        }
        listeners.forEach { it.onServiceStateChanged(null) }
    }
}
