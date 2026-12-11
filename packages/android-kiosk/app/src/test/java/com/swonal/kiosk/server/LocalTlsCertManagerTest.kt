package com.swonal.kiosk.server

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class LocalTlsCertManagerTest {
    private fun loadKeys(dir: File) = KeyStore.getInstance("PKCS12").apply {
        File(dir, "swonal-local-https.p12").inputStream().use { load(it, "swonal-local-tls".toCharArray()) }
    }

    private fun leaf(keys: KeyStore) = keys.getCertificate("swonal") as X509Certificate

    @Test
    fun keepsRootAndRenewsLeafForAllAddresses(@TempDir dir: File) {
        val first = LocalTlsCertManager(dir).createMaterial(listOf("192.168.0.140"))
        val firstLeaf = leaf(loadKeys(dir))
        val reloaded = LocalTlsCertManager(dir).createMaterial(listOf("192.168.0.140"))
        assertEquals(first.caPem, reloaded.caPem)
        assertEquals(firstLeaf, leaf(loadKeys(dir)))

        val next = LocalTlsCertManager(dir).createMaterial(listOf("192.168.0.141", "10.0.0.12"))
        val nextLeaf = leaf(loadKeys(dir))
        assertNotEquals(firstLeaf, nextLeaf)
        assertEquals(first.caPem, next.caPem)
        assertEquals(first.caFileSha256, next.caFileSha256)
        val ca = CertificateFactory.getInstance("X.509")
            .generateCertificate(next.caPem.byteInputStream()) as X509Certificate
        nextLeaf.verify(ca.publicKey)
        assertArrayEquals(ca.encoded, loadKeys(dir).getCertificateChain("swonal")[1].encoded)
        assertEquals(
            setOf("localhost", "127.0.0.1", "192.168.0.141", "10.0.0.12"),
            nextLeaf.subjectAlternativeNames.map { it[1].toString() }.toSet()
        )
        val fileHash = MessageDigest.getInstance("SHA-256").digest(next.caPem.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(next.caFileSha256, fileHash)
    }

    @Test
    fun retainsLegacyTrustUntilNewLeafIsNeeded(@TempDir dir: File) {
        val manager = LocalTlsCertManager(dir)
        val first = manager.createMaterial(listOf("192.168.0.140"))
        val keys = loadKeys(dir).apply { deleteEntry("swonal-root") }
        File(dir, "swonal-local-https.p12").outputStream().use { keys.store(it, "swonal-local-tls".toCharArray()) }
        assertEquals(first.caPem, manager.createMaterial(listOf("192.168.0.140")).caPem)

        val migrated = manager.createMaterial(listOf("192.168.0.141"))
        assertNotEquals(first.caPem, migrated.caPem)
        assertTrue(loadKeys(dir).isKeyEntry("swonal-root"))
        assertEquals(migrated.caPem, manager.createMaterial(listOf("192.168.0.142")).caPem)
    }
}
