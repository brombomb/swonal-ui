package com.swonal.kiosk.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.swonal.kiosk.theme.SwonalPalette

/**
 * Opens external HTTP/HTTPS links via Android's [Intent.ACTION_VIEW], falling back
 * gracefully with a Toast when no browser is installed on the Tonal kiosk.
 */
object InAppWebLauncher {

    @Suppress("UNUSED_PARAMETER")
    fun open(context: Context, url: String, title: String, palette: SwonalPalette) {
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (uri == null || (scheme != "http" && scheme != "https")) {
            Toast.makeText(context, "Invalid URL", Toast.LENGTH_SHORT).show()
            return
        }

        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            context.startActivity(viewIntent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                context,
                "No browser installed on this device — open this link on your phone instead.",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(
                context,
                "Unable to open link on this device — open it on your phone instead.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
