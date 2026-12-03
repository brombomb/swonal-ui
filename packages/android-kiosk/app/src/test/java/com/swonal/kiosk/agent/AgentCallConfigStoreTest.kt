package com.swonal.kiosk.agent

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.PlaintextTestCipher
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AgentCallConfigStoreTest {

    private lateinit var db: SwonalDatabase
    private lateinit var store: AgentCallConfigStore

    private val prefixCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String = "ENC:$plaintext"
        override fun decrypt(stored: String): String? =
            if (stored.startsWith("ENC:")) stored.removePrefix("ENC:") else stored
    }

    @BeforeEach
    fun setUp() {
        db = SwonalDatabase(":memory:", PlaintextTestCipher)
        store = AgentCallConfigStore(db, prefixCipher)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `saves and masks hermes token while encrypting at rest`() = runBlocking {
        val saved = store.saveConfig(
            backend = "hermes",
            hermesBaseUrl = "http://192.168.1.50:8765/",
            hermesToken = "hermes-secret-9876",
            hermesSessionId = "gym-session",
            ttsMode = StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO,
            handsFree = false,
            injectWorkoutContext = true
        )

        assertEquals(AgentBackendType.HERMES, saved.backend)
        assertEquals("http://192.168.1.50:8765", saved.hermesBaseUrl)
        assertTrue(saved.hasToken)
        assertEquals("••••9876", saved.tokenHint)
        assertEquals("gym-session", saved.hermesSessionId)
        assertFalse(saved.handsFree)
        assertTrue(saved.isConfigured)

        val stored = store.loadStored()
        assertNotEquals("hermes-secret-9876", stored.hermesTokenEnc)
        assertEquals("ENC:hermes-secret-9876", stored.hermesTokenEnc)

        val resolved = store.getResolvedConfig()
        assertEquals("hermes-secret-9876", resolved.hermesToken)
    }

    @Test
    fun `rejects loopback and non-http URLs`() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                store.saveConfig(hermesBaseUrl = "http://127.0.0.1:8765")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                store.saveConfig(hermesBaseUrl = "ftp://192.168.1.50:21")
            }
        }
    }
}
