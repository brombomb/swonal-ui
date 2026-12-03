package com.swonal.kiosk.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import java.io.File

/**
 * Process-wide singleton holder for [GeckoRuntime] so [SwonalWebActivity] and the embedded
 * YouTube Music player share one Gecko engine without ever instantiating a second runtime.
 */
object SwonalGeckoRuntime {

    @Volatile
    private var sharedRuntime: GeckoRuntime? = null

    fun warmup(appContext: Context) {
        if (sharedRuntime != null) return
        Handler(Looper.getMainLooper()).post {
            try {
                getOrCreate(appContext.applicationContext, isDark = true)
            } catch (e: Exception) {
                Log.w("SwonalGecko", "Gecko runtime warmup ignored: ${e.message}")
            }
        }
    }

    fun getOrCreate(appContext: Context, isDark: Boolean): GeckoRuntime {
        val existing = sharedRuntime
        if (existing != null) {
            existing.settings.preferredColorScheme = if (isDark) {
                GeckoRuntimeSettings.COLOR_SCHEME_DARK
            } else {
                GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            }
            return existing
        }
        synchronized(this) {
            sharedRuntime?.let { rt ->
                rt.settings.preferredColorScheme = if (isDark) {
                    GeckoRuntimeSettings.COLOR_SCHEME_DARK
                } else {
                    GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
                }
                return rt
            }

            // Safe fallback configuration for MediaTek MT8173 / Mali-T860 on Android 6.0 (API 23).
            // Disabling isolated GPU/RDD processes avoids SIGSEGV on legacy GLES drivers.
            val configFile = File(appContext.applicationContext.filesDir, "geckoview-config.yaml")
            runCatching {
                configFile.writeText(
                    """
                    prefs:
                      layers.gpu-process.enabled: false
                      gfx.webrender.software: true
                      media.rdd-process.enabled: false
                    """.trimIndent()
                )
            }

            val settings = GeckoRuntimeSettings.Builder()
                .preferredColorScheme(
                    if (isDark) GeckoRuntimeSettings.COLOR_SCHEME_DARK
                    else GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
                )
                .consoleOutput(false)
                .configFilePath(configFile.absolutePath)
                .build()
            return GeckoRuntime.create(appContext.applicationContext, settings).also {
                sharedRuntime = it
            }
        }
    }
}
