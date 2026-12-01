package com.swonal.kiosk.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.swonal.kiosk.model.WorkoutSkin

class WorkoutSkins(context: Context) {
    private val prefs = context.getSharedPreferences("workout_layout", Context.MODE_PRIVATE)
    private val installed = prefs.all.filterKeys { it.startsWith("skin/") }.values
        .filterIsInstance<String>().mapNotNull { runCatching { WorkoutSkin.parse(it) }.getOrNull() }
        .associateBy { it.id }.toMutableMap()

    companion object {
        fun decodeBackdrop(encoded: String): Bitmap {
            val bytes = Base64.decode(encoded, Base64.DEFAULT)
            val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
            require(info.outMimeType in setOf("image/png", "image/jpeg") &&
                info.outWidth in 1..1280 && info.outHeight in 1..1280) {
                "Backdrop artwork must be PNG or JPEG, up to 1280 pixels per side."
            }
            return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "Cannot read backdrop artwork." }
        }
    }

    fun choices() = listOf(WorkoutSkin.classic, WorkoutSkin.minimalist) +
        installed.values.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))

    fun selected(profile: String?): WorkoutSkin {
        if (profile == null) return WorkoutSkin.classic
        val id = prefs.getString("selected/$profile", null)
        return when (id) {
            null -> if (prefs.getBoolean("studio/$profile", false)) WorkoutSkin.minimalist else WorkoutSkin.classic
            WorkoutSkin.minimalist.id -> WorkoutSkin.minimalist
            else -> installed[id] ?: WorkoutSkin.classic
        }
    }

    fun select(profile: String, skin: WorkoutSkin) {
        prefs.edit().putString("selected/$profile", skin.id).apply()
    }

    fun remove(skin: WorkoutSkin) {
        if (installed.remove(skin.id) == null) return
        val edit = prefs.edit().remove("skin/${skin.id}")
        prefs.all.forEach { (key, value) ->
            if (key.startsWith("selected/") && value == skin.id) edit.putString(key, WorkoutSkin.classic.id)
        }
        edit.apply()
    }

    fun install(text: String): WorkoutSkin {
        val skin = WorkoutSkin.parse(text)
        skin.validateUpdate(installed[skin.id])
        require(installed.size < 24 || installed.containsKey(skin.id)) { "The skin library holds 24 custom skins." }
        skin.backdropImage?.let { decodeBackdrop(it).recycle() }
        require(installed.values.none { it.id != skin.id && it.name.equals(skin.name, true) }) {
            "Another installed skin already uses that name."
        }
        prefs.edit().putString("skin/${skin.id}", skin.document()).apply()
        installed[skin.id] = skin
        return skin
    }
}
