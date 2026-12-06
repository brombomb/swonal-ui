package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.security.ProviderException

class SecretCipherFallbackTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `LocalAesGcmCipher encrypts with random IVs and persists key across instances`() {
        val keyFile = tempDir.resolve(".swonal_local_aes_key").toFile()
        val cipher1 = LocalAesGcmCipher(keyFile)

        val secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val enc1 = cipher1.encrypt(secret)
        val enc2 = cipher1.encrypt(secret)

        assertTrue(enc1.startsWith(LocalAesGcmCipher.ENC_SW_PREFIX))
        assertNotEquals(secret, enc1)
        assertNotEquals(enc1, enc2)
        assertEquals(secret, cipher1.decrypt(enc1))
        assertEquals(secret, cipher1.decrypt(enc2))

        val cipher2 = LocalAesGcmCipher(keyFile)
        assertEquals(secret, cipher2.decrypt(enc1))
        assertNull(cipher2.decrypt("${LocalAesGcmCipher.ENC_SW_PREFIX}corrupt!!"))
        assertEquals("", cipher2.encrypt("   "))
    }

    @Test
    fun `FallbackSecretCipher uses primary when available and falls back when primary throws`() {
        val keyFile = tempDir.resolve(".swonal_fallback_key").toFile()
        val fallback = LocalAesGcmCipher(keyFile)
        var primaryAvailable = true
        var primaryErrorCount = 0

        val mockPrimary = object : SecretCipher {
            override fun encrypt(plaintext: String): String {
                if (!primaryAvailable) throw ProviderException("Keystore unavailable")
                return "enc_v1:${Base64Compat.encodeStd(plaintext.toByteArray(Charsets.UTF_8))}"
            }

            override fun decrypt(stored: String): String? {
                if (!stored.startsWith("enc_v1:")) return null
                return String(Base64Compat.decode(stored.removePrefix("enc_v1:")), Charsets.UTF_8)
            }
        }

        val combined = FallbackSecretCipher(
            primary = mockPrimary,
            fallback = fallback,
            onPrimaryError = { primaryErrorCount++ }
        )

        val primaryEnc = combined.encrypt("primary-secret")
        assertTrue(primaryEnc.startsWith("enc_v1:"))
        assertEquals("primary-secret", combined.decrypt(primaryEnc))
        assertEquals(0, primaryErrorCount)

        primaryAvailable = false
        val fallbackEnc = combined.encrypt("fallback-secret")
        assertTrue(fallbackEnc.startsWith(LocalAesGcmCipher.ENC_SW_PREFIX))
        assertEquals("fallback-secret", combined.decrypt(fallbackEnc))
        assertEquals("primary-secret", combined.decrypt(primaryEnc))
        assertEquals("legacy-plaintext", combined.decrypt("legacy-plaintext"))
        assertEquals(1, primaryErrorCount)
    }
}
