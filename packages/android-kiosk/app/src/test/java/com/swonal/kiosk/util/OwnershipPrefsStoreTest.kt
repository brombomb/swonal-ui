package com.swonal.kiosk.util

import android.content.SharedPreferences
import com.swonal.kiosk.util.OwnershipUncertainty.BootScopedPrefsStore.Companion.PathState
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [OwnershipUncertainty.BootScopedPrefsStore] over a map-backed [SharedPreferences]: Android 6
 * loads a preferences file it can't read or parse as an empty map, which must not read as "no
 * marker".
 */
class OwnershipPrefsStoreTest {

    private class MapPrefs : SharedPreferences {
        val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private val emptyMap = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map />\n"
    private val corrupt = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <string name=\"uncert"

    /** [file]: the file's text; null for no file; [UNREADABLE] for one that can't be read. */
    private fun store(prefs: MapPrefs, file: String?) = OwnershipUncertainty.BootScopedPrefsStore(
        prefs,
        readFile = { if (file === UNREADABLE) throw java.io.IOException("EACCES") else file },
        bootId = { "boot-1" },
        elapsedMs = { 1_000L }
    )

    @Test
    fun `a file that exists but loads with no keys is unreadable, so both markers read as set`() {
        for (file in listOf(corrupt, UNREADABLE, "")) {
            val unreadable = store(MapPrefs(), file)
            assertTrue(unreadable.markedThisBoot(), "'$file'")
            assertTrue(unreadable.bootWorkPendingThisBoot(), "'$file'")
            val ownership = OwnershipUncertainty(unreadable).apply { load() }
            assertTrue(ownership.isUncertain(), "an unreadable marker file is uncertain, not 'no marker'")
        }
    }

    @Test
    fun `no file at all is no marker`() {
        val missing = store(MapPrefs(), file = null)
        assertFalse(missing.markedThisBoot())
        assertFalse(missing.bootWorkPendingThisBoot())
        assertFalse(OwnershipUncertainty(missing).apply { load() }.isUncertain())
    }

    @Test
    fun `an empty map an earlier build left (its clear removed every key) is no marker`() {
        val legacyEmpty = store(MapPrefs(), emptyMap)
        assertFalse(legacyEmpty.markedThisBoot())
        assertFalse(legacyEmpty.bootWorkPendingThisBoot())
        assertFalse(OwnershipUncertainty(legacyEmpty).apply { load() }.isUncertain())
    }

    @Test
    fun `a write to an unreadable store keeps it uncertain, so the readable file it leaves isn't 'no marker'`() {
        val prefs = MapPrefs()
        val unreadable = store(prefs, corrupt)
        // The boot hook writes before load() reads: the commit replaces the corrupt file.
        assertTrue(unreadable.markBootWorkPending())
        assertTrue(unreadable.clearBootWorkPending())
        assertTrue(unreadable.markedThisBoot(), "the uncertain mark was written with it")
        assertTrue(prefs.data.containsKey("uncertain_boot_id"))
    }

    @Test
    fun `every write leaves a key, so a store cleared again still reads as readable`() {
        val prefs = MapPrefs()
        val written = store(prefs, emptyMap)
        assertTrue(written.markBootWorkPending())
        assertTrue(written.clearBootWorkPending())
        assertTrue(prefs.data.isNotEmpty())
        assertFalse(written.bootWorkPendingThisBoot())
        assertFalse(written.markedThisBoot())
    }

    @Test
    fun `a file from before the written key still reads its markers`() {
        val prefs = MapPrefs()
        prefs.data["uncertain_boot_id"] = "boot-0"
        prefs.data["uncertain_elapsed_ms"] = 5_000L
        val legacy = store(prefs, corrupt) // keys loaded: the file isn't looked at
        assertFalse(legacy.markedThisBoot(), "an older boot's mark")
        prefs.data["uncertain_boot_id"] = "boot-1"
        assertTrue(legacy.markedThisBoot(), "this boot's mark")
    }

    @Test
    fun `the readability rule`() {
        val rule = OwnershipUncertainty.BootScopedPrefsStore.Companion
        assertTrue(rule.unreadable(0) { corrupt })
        assertTrue(rule.unreadable(0) { throw java.io.IOException() })
        assertFalse(rule.unreadable(0) { null })
        assertFalse(rule.unreadable(0) { emptyMap })
        assertFalse(rule.unreadable(0) { "<map/>" })
        assertFalse(rule.unreadable(1) { throw AssertionError("not read when keys loaded") })
    }

    // --- whether the file is there: confirmed absent vs can't tell -------------------------------

    private fun probeStore(primary: PathState, backup: PathState, text: String = emptyMap) =
        OwnershipUncertainty.BootScopedPrefsStore(
            MapPrefs(),
            readFile = {
                OwnershipUncertainty.BootScopedPrefsStore.fileText(
                    primary = "prefs.xml",
                    backup = "prefs.xml.bak",
                    state = { if (it.endsWith(".bak")) backup else primary },
                    read = { text }
                )
            },
            bootId = { "boot-1" },
            elapsedMs = { 1_000L }
        )

    @Test
    fun `a file and backup confirmed absent is no marker`() {
        val absent = probeStore(PathState.ABSENT, PathState.ABSENT)
        assertFalse(absent.markedThisBoot())
        assertFalse(OwnershipUncertainty(absent).apply { load() }.isUncertain())
    }

    @Test
    fun `a file or backup whose existence can't be told (an access error) is uncertain`() {
        for ((primary, backup) in listOf(
            PathState.UNKNOWN to PathState.ABSENT,
            PathState.ABSENT to PathState.UNKNOWN,
            PathState.UNKNOWN to PathState.UNKNOWN
        )) {
            val doubtful = probeStore(primary, backup)
            assertTrue(doubtful.markedThisBoot(), "primary=$primary backup=$backup")
            assertTrue(OwnershipUncertainty(doubtful).apply { load() }.isUncertain(), "primary=$primary backup=$backup")
        }
    }

    @Test
    fun `a file that is there is read, the backup only when the file is confirmed absent`() {
        assertFalse(probeStore(PathState.PRESENT, PathState.UNKNOWN).markedThisBoot(), "an empty map, backup not looked at")
        assertFalse(probeStore(PathState.ABSENT, PathState.PRESENT).markedThisBoot(), "the backup's empty map")
        assertTrue(probeStore(PathState.ABSENT, PathState.PRESENT, text = corrupt).markedThisBoot(), "a corrupt backup")
    }

    private companion object {
        val UNREADABLE = String(charArrayOf('?'))
    }
}
