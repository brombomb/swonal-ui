package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.theme.ThemePacks
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/** The per-profile theme pack: kept on this kiosk under `theme_pack_<userId>`, Classic when unset or unknown. */
class ThemePackStorageTest {

    private class MemoryPrefs : SharedPreferences {
        val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        // Like Android's: a value of another type is a ClassCastException, not the default.
        override fun getString(key: String?, defValue: String?): String? =
            if (data.containsKey(key)) data[key] as String? else defValue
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

    private fun testContext(dir: File, prefs: SharedPreferences): Context =
        object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }

    private val seedJson = """
        {
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-sam", "name": "Sam", "avatarColor": "#FF007A", "weightUnit": "KG" }
          ],
          "exercises": []
        }
    """.trimIndent()

    private fun withRepo(memory: MemoryPrefs = MemoryPrefs(), body: suspend (repo: SwonalRepository, memory: MemoryPrefs) -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-theme-pack-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir, memory)),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                body(repo, memory)
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `preferences store a pack per profile and forget Classic`() {
        val memory = MemoryPrefs()
        val prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-theme-prefs-").toFile(), memory))
        assertNull(prefs.getThemePackId("u1"))
        prefs.setThemePackId("u1", "graphite")
        prefs.setThemePackId("u2", "midnight")
        assertEquals("graphite", memory.data["theme_pack_u1"])
        assertEquals("graphite", prefs.getThemePackId("u1"))
        assertEquals(mapOf("u1" to "graphite", "u2" to "midnight"), prefs.themePackIdsByUser())
        prefs.setThemePackId("u1", ThemePacks.CLASSIC_ID)
        assertFalse(memory.data.containsKey("theme_pack_u1"))
        prefs.setThemePackId("u2", null)
        assertEquals(emptyMap<String, String>(), prefs.themePackIdsByUser())
    }

    @Test
    fun `a corrupt stored value reads as unset`() {
        val memory = MemoryPrefs()
        memory.data["theme_pack_u1"] = 42
        memory.data["theme_pack_u2"] = "   "
        memory.data["theme_pack_"] = "graphite"
        memory.data["theme_pack_u3"] = "midnight"
        val prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-theme-prefs-").toFile(), memory))
        assertNull(prefs.getThemePackId("u1"))
        assertNull(prefs.getThemePackId("u2"))
        assertEquals(mapOf("u3" to "midnight"), prefs.themePackIdsByUser())
    }

    @Test
    fun `a stored pack is the profile's at startup, and unknown or corrupt ids are Classic`() {
        val memory = MemoryPrefs()
        memory.data["theme_pack_u-alex"] = "high-contrast"
        memory.data["theme_pack_u-sam"] = "a-pack-from-a-newer-build"
        withRepo(memory) { repo, _ ->
            val st = repo.uiStateFlow.value
            assertEquals("high-contrast", st.themePackIdFor("u-alex"))
            assertEquals(ThemePacks.CLASSIC_ID, st.themePackIdFor("u-sam"))
            // The unknown id stays stored (a newer build may know it); this build just shows Classic.
            assertEquals("a-pack-from-a-newer-build", memory.data["theme_pack_u-sam"])
        }
        memory.data["theme_pack_u-alex"] = 7
        withRepo(memory) { repo, _ ->
            assertEquals(ThemePacks.CLASSIC_ID, repo.uiStateFlow.value.themePackIdFor("u-alex"))
        }
    }

    @Test
    fun `picking a pack saves it for the active profile only and changes the palette at once`() = withRepo { repo, memory ->
        val alex = repo.uiStateFlow.value.activeUser!!.id
        assertEquals(ThemePacks.CLASSIC_ID, repo.uiStateFlow.value.activeThemePackId)

        assertTrue(repo.setThemePack(alex, "midnight"))
        val st = repo.uiStateFlow.value
        assertEquals("midnight", st.activeThemePackId)
        assertEquals("midnight", memory.data["theme_pack_$alex"])
        assertEquals(SwonalThemeTokens.resolve(st.activeThemeMode, st.activeAccentHex, true, ThemePacks.MIDNIGHT), st.palette(true))
        val other = st.users.first { it.id != alex }.id
        assertEquals(ThemePacks.CLASSIC_ID, st.themePackIdFor(other))

        // Unknown ids are ignored; Classic clears the key.
        assertFalse(repo.setThemePack(alex, "no-such-pack"))
        assertEquals("midnight", repo.uiStateFlow.value.activeThemePackId)
        assertTrue(repo.setThemePack(alex, ThemePacks.CLASSIC_ID))
        assertEquals(ThemePacks.CLASSIC_ID, repo.uiStateFlow.value.activeThemePackId)
        assertFalse(memory.data.containsKey("theme_pack_$alex"))
        assertEquals(SwonalThemeTokens.resolve(st.activeThemeMode, st.activeAccentHex, true), repo.uiStateFlow.value.palette(true))
    }

    @Test
    fun `a pick from a card drawn for another lifter is refused and saves nothing`() = withRepo { repo, memory ->
        // CodeRabbit on #367: the Settings card's tiles keep the lifter they were drawn for. If a
        // Work-In rotation or a switch makes another lifter active before the card redraws, a tap on
        // the old card must not give the new lifter the first one's pick.
        val alex = repo.uiStateFlow.value.activeUser!!.id
        val sam = repo.uiStateFlow.value.users.first { it.id != alex }.id
        repo.switchUser(sam)
        val deadline = System.currentTimeMillis() + 5_000
        while (repo.uiStateFlow.value.activeUser?.id != sam && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(sam, repo.uiStateFlow.value.activeUser?.id)

        assertFalse(repo.setThemePack(alex, "graphite"))
        assertFalse(repo.setThemePack(null, "graphite"))
        val st = repo.uiStateFlow.value
        assertEquals(ThemePacks.CLASSIC_ID, st.themePackIdFor(sam))
        assertEquals(ThemePacks.CLASSIC_ID, st.themePackIdFor(alex))
        assertFalse(memory.data.keys.any { it.startsWith("theme_pack_") }, memory.data.keys.toString())

        // The card redrawn for Sam saves for Sam, and Classic still clears the key.
        assertTrue(repo.setThemePack(sam, "graphite"))
        assertEquals("graphite", memory.data["theme_pack_$sam"])
        assertEquals("graphite", repo.uiStateFlow.value.activeThemePackId)
        assertTrue(repo.setThemePack(sam, ThemePacks.CLASSIC_ID))
        assertFalse(memory.data.containsKey("theme_pack_$sam"))
    }
}
