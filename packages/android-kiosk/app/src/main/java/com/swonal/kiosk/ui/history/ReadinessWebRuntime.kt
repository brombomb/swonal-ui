package com.swonal.kiosk.ui.history

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

/** Lazily starts the modern renderer needed by the offline readiness dashboard on API 23. */
internal object ReadinessWebRuntime {
    private var sharedRuntime: GeckoRuntime? = null
    private val runtimeMutex = Mutex()

    suspend fun getOrCreateRuntime(appContext: Context, isDark: Boolean): GeckoRuntime =
        withContext(Dispatchers.Main.immediate) {
            runtimeMutex.withLock {
                val colorScheme = if (isDark) GeckoRuntimeSettings.COLOR_SCHEME_DARK
                    else GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
                sharedRuntime?.let { runtime ->
                    runtime.settings.preferredColorScheme = colorScheme
                    return@withLock runtime
                }

                // Software rendering avoids GPU child process crashes on the Tonal V1.
                val configFile = withContext(Dispatchers.IO) {
                    java.io.File(appContext.filesDir, "geckoview-config.yaml").apply {
                        writeText(
                            """
                            prefs:
                              layers.gpu-process.enabled: false
                              gfx.webrender.software: true
                              media.rdd-process.enabled: false
                            """.trimIndent()
                        )
                    }
                }
                val settings = GeckoRuntimeSettings.Builder()
                    .preferredColorScheme(colorScheme)
                    .consoleOutput(false)
                    .configFilePath(configFile.absolutePath)
                    .build()
                GeckoRuntime.create(appContext, settings).also { sharedRuntime = it }
            }
        }
}
