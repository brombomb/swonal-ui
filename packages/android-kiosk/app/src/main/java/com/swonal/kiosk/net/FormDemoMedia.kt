package com.swonal.kiosk.net

import com.swonal.kiosk.db.BuiltInExerciseCatalog
import com.swonal.kiosk.model.Exercise

/** Resolve only at playback. Never write device-specific paths to synced exercise rows. */
internal class FormDemoMedia(private val catalog: BuiltInExerciseCatalog) {
    private val entries = catalog.entries.associateBy { it.key }

    fun resolve(exercise: Exercise, lookup: (String) -> String? = { null }): String? {
        val key = exercise.catalogKey ?: catalog.keyOfId[exercise.id] ?: return exercise.mediaUrl
        val entry = entries[key] ?: return exercise.mediaUrl
        val url = exercise.mediaUrl?.trim()
        val reviewCopy = url == "/media/swonal-form-20261213/$key.mp4"
        val defaultMedia = url.isNullOrEmpty() || url == entry.mediaUrl || reviewCopy ||
            catalog.legacyOf(entry)?.values?.any { it.mediaUrl == url } == true
        if (!defaultMedia) return exercise.mediaUrl
        return lookup(key) ?: if (reviewCopy) entry.mediaUrl else exercise.mediaUrl
    }
}
