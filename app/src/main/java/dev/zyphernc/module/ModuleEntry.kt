package dev.zyphernc.module

import android.app.Activity
import android.util.Log
import android.widget.Toast
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.atomic.AtomicBoolean

class ModuleEntry : XposedModule() {
    companion object {
        private const val TAG = "ZypherNC"
    }

    private val toastShown = AtomicBoolean(false)

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return

        runCatching {
            val onResume = Activity::class.java.getDeclaredMethod("onResume")
            hook(onResume)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    if (toastShown.compareAndSet(false, true)) {
                        val activity = chain.thisObject as? Activity
                        if (activity != null) {
                            Toast.makeText(
                                activity,
                                "ZypherNC: Working successfully",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    result
                }
        }.onFailure { err ->
            log(Log.ERROR, TAG, "Failed to hook Activity.onResume", err)
        }
    }
}
