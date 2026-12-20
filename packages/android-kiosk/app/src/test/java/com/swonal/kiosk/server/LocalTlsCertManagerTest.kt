package com.swonal.kiosk.server

import com.swonal.kiosk.util.requireHostCapability
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import org.junit.jupiter.api.Assertions.assertFalse
import java.io.FileInputStream
import org.junit.jupiter.api.Assertions.assertThrows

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
    fun generatesAndReloadsPkcs12AndPemWithLanSans(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val manager = LocalTlsCertManager(tlsDir)

        val ksFile = manager.ensureKeystore(listOf("192.168.0.140"))
        assertTrue(ksFile.exists())
        val firstMtime = ksFile.lastModified()

        // Calling again with identical IPs reuses cached keystore
        val ksFile2 = manager.ensureKeystore(listOf("192.168.0.140"))
        assertEquals(ksFile.absolutePath, ksFile2.absolutePath)
        assertEquals(firstMtime, ksFile2.lastModified())

        // Verify PKCS#12 chain and SAN entries
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(ksFile).use { ks.load(it, "swonal-local-tls".toCharArray()) }
        val chain = ks.getCertificateChain("swonal")
        assertNotNull(chain)
        assertEquals(2, chain.size)

        val leaf = chain[0] as X509Certificate
        val ca = chain[1] as X509Certificate
        assertTrue(ca.basicConstraints >= 0)
        assertEquals(-1, leaf.basicConstraints)

        val sans = leaf.subjectAlternativeNames?.map { it[1].toString() }.orEmpty()
        assertTrue(sans.contains("localhost"), "Expected localhost DNS SAN, got $sans")
        assertTrue(sans.contains("127.0.0.1"), "Expected 127.0.0.1 IP SAN, got $sans")
        assertTrue(sans.contains("192.168.0.140"), "Expected LAN IP SAN, got $sans")

        // Verify PEM export and SSLServerSocketFactory creation
        val pem = manager.getCaCertificatePem(listOf("192.168.0.140"))
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertTrue(pem.trimEnd().endsWith("-----END CERTIFICATE-----"))

        val factory = manager.createServerSocketFactory(listOf("192.168.0.140"))
        assertNotNull(factory)
    }

    // ---- #294: boot before the clock is set / before Wi-Fi has an address ----

    private val day = 24L * 60L * 60L * 1000L
    private val realNow = 1_796_000_000_000L // 2026-11-30
    private val boot2009 = 1_230_768_000_000L // 2009-01-01, what the Tonal reads before NTP

    private class Clock(var now: Long) : () -> Long {
        override fun invoke(): Long = now
    }

    private fun chain(tlsDir: File): List<X509Certificate> {
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(File(tlsDir, "swonal-local-https.p12")).use { ks.load(it, "swonal-local-tls".toCharArray()) }
        return ks.getCertificateChain("swonal").map { it as X509Certificate }
    }

    private fun ipSans(cert: X509Certificate): Set<String> =
        cert.subjectAlternativeNames.orEmpty().filter { it[0] == 7 }.map { it[1].toString() }.toSet()

    private fun caPem(tlsDir: File) = File(tlsDir, "swonal-local-ca.crt").readText()

    @Test
    fun rebootWithUnsetClockAndNoWifiKeepsCaAndServerCertificate(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        LocalTlsCertManager(tlsDir, clock).ensureKeystore(listOf("192.168.0.140"))
        val pem = caPem(tlsDir)
        val leaf = chain(tlsDir)[0]

        // Power cycle: new process, clock reads 2009, Wi-Fi has no address yet.
        clock.now = boot2009
        val afterBoot = LocalTlsCertManager(tlsDir, clock)
        assertFalse(afterBoot.isClockSet())
        afterBoot.ensureKeystore(emptyList())
        assertEquals(pem, caPem(tlsDir))
        assertEquals(leaf, chain(tlsDir)[0])
        assertTrue(ipSans(chain(tlsDir)[0]).contains("192.168.0.140"))
    }

    @Test
    fun ipChangeReissuesOnlyTheServerCertificate(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.ensureKeystore(listOf("192.168.0.140"))
        val pem = caPem(tlsDir)
        val oldLeaf = chain(tlsDir)[0]

        // Even with the clock unset, a new address gets a new server certificate from the same CA.
        clock.now = boot2009
        manager.ensureKeystore(listOf("192.168.0.155"))
        val newChain = chain(tlsDir)
        assertEquals(pem, caPem(tlsDir))
        assertNotEquals(oldLeaf, newChain[0])
        assertEquals(setOf("127.0.0.1", "192.168.0.155"), ipSans(newChain[0]))
        newChain[0].verify(newChain[1].publicKey)
        assertEquals(pem, LocalTlsCertManager.toPem(newChain[1]))
        // Dated from real time (a day after the CA was made), never from the 2009 clock.
        assertTrue(newChain[0].notBefore.time >= newChain[1].notBefore.time)
        assertTrue(newChain[0].notAfter.time > realNow + 365L * day)
    }

    @Test
    fun firstStartOnUnsetClockDatesCertificatesFromTheFloor(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        LocalTlsCertManager(tlsDir, Clock(boot2009)).ensureKeystore(listOf("192.168.0.140"))
        val (leaf, ca) = chain(tlsDir)
        val floor = LocalTlsCertManager.MIN_PLAUSIBLE_TIME_MS
        assertTrue(ca.notBefore.time >= floor - day, "CA notBefore ${ca.notBefore}")
        assertTrue(leaf.notBefore.time >= floor - day, "leaf notBefore ${leaf.notBefore}")
        assertTrue(ca.notAfter.time > floor + 9L * 365L * day)
    }

    @Test
    fun expiredCertificatesFromAnOlderBuildAreReplaced(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        // What older builds wrote on a 2009 clock: CA + leaf valid 2009-2011ish, no CA keystore.
        LocalTlsCertManager(tlsDir, Clock(boot2009), minPlausibleTimeMs = 0L).ensureKeystore(emptyList())
        File(tlsDir, "swonal-local-ca.p12").delete()
        val oldPem = caPem(tlsDir)

        // Even before the clock is set, a certificate that ended before 2026 is never reused.
        LocalTlsCertManager(tlsDir, Clock(boot2009)).ensureKeystore(listOf("192.168.0.140"))
        val (leaf, ca) = chain(tlsDir)
        assertNotEquals(oldPem, caPem(tlsDir))
        assertTrue(ca.notAfter.time > realNow)
        assertTrue(leaf.notAfter.time > realNow)
        assertTrue(File(tlsDir, "swonal-local-ca.p12").exists())
    }

    @Test
    fun setupFromAnOlderBuildGetsANewCaOnceThenKeepsIt(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        LocalTlsCertManager(tlsDir, clock).ensureKeystore(listOf("192.168.0.140"))
        File(tlsDir, "swonal-local-ca.p12").delete() // older builds never kept the CA key
        File(tlsDir, "san-ips.txt").writeText("127.0.0.1,192.168.0.140")
        val legacyPem = caPem(tlsDir)

        val upgraded = LocalTlsCertManager(tlsDir, clock)
        upgraded.ensureKeystore(listOf("192.168.0.140"))
        val newPem = caPem(tlsDir)
        assertNotEquals(legacyPem, newPem)
        assertTrue(File(tlsDir, "swonal-local-ca.p12").exists())
        assertFalse(File(tlsDir, "san-ips.txt").exists())
        val (leaf, ca) = chain(tlsDir)
        leaf.verify(ca.publicKey)
        assertEquals(newPem, LocalTlsCertManager.toPem(ca))

        // From then on a reboot (2009 clock, no Wi-Fi yet) keeps it.
        clock.now = boot2009
        LocalTlsCertManager(tlsDir, clock).ensureKeystore(emptyList())
        assertEquals(newPem, caPem(tlsDir))
        assertEquals(leaf, chain(tlsDir)[0])
    }

    @Test
    fun lostCaPemIsRewrittenFromTheCaThatSignedTheServerCertificate(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val manager = LocalTlsCertManager(tlsDir, Clock(realNow))
        manager.ensureKeystore(listOf("192.168.0.140"))
        val pem = caPem(tlsDir)
        File(tlsDir, "swonal-local-ca.crt").writeText("stale")
        assertEquals(pem, manager.getCaCertificatePem(listOf("192.168.0.140")))
        assertEquals(pem, LocalTlsCertManager.toPem(chain(tlsDir)[1]))
    }

    @Test
    fun serverCertificateNearExpiryIsRenewedWithTheSameCa(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.ensureKeystore(listOf("192.168.0.140"))
        val pem = caPem(tlsDir)
        val leaf = chain(tlsDir)[0]

        clock.now = leaf.notAfter.time - 10L * day
        manager.ensureKeystore(listOf("192.168.0.140"))
        val renewed = chain(tlsDir)[0]
        assertNotEquals(leaf, renewed)
        assertEquals(pem, caPem(tlsDir))
        assertTrue(renewed.notAfter.time > clock.now + 365L * day)
    }

    @Test
    fun serverCertificateMeetsIosRules(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        LocalTlsCertManager(tlsDir, Clock(realNow)).ensureKeystore(listOf("192.168.0.140"))
        val leaf = chain(tlsDir)[0]
        assertTrue(leaf.extendedKeyUsage.contains("1.3.6.1.5.5.7.3.1"), "serverAuth EKU")
        assertTrue(leaf.notAfter.time - leaf.notBefore.time <= 825L * day)
    }

    @Test
    fun listenerRefreshIsAskedForOnlyWhenTheServedCertificateChanged(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val manager = LocalTlsCertManager(tlsDir, Clock(boot2009))
        assertFalse(manager.listenerNeedsRefresh(listOf("192.168.0.140")), "nothing served yet")

        // Boot: listener started before Wi-Fi had an address.
        manager.createServerSocketFactory(emptyList())
        assertFalse(manager.listenerNeedsRefresh(emptyList()))
        // Wi-Fi comes up.
        assertTrue(manager.listenerNeedsRefresh(listOf("192.168.0.140")))
        manager.createServerSocketFactory(listOf("192.168.0.140"))
        assertFalse(manager.listenerNeedsRefresh(listOf("192.168.0.140")))
        assertFalse(manager.listenerNeedsRefresh(emptyList()), "Wi-Fi drop keeps the certificate")
    }

    @Test
    fun caDownloadMatchesTheRunningListenerWhileARenewalIsPrepared(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.createServerSocketFactory(listOf("192.168.0.140"))
        val servedPem = caPem(tlsDir)

        // The CA enters its renewal window: the watcher's check makes a new CA on disk...
        val ca = chain(tlsDir)[1]
        clock.now = ca.notAfter.time - 10L * day
        assertTrue(manager.listenerNeedsRefresh(listOf("192.168.0.140")))
        assertNotEquals(servedPem, caPem(tlsDir))
        // ...but phones keep getting the CA the running listener presents until it restarts.
        assertEquals(servedPem, manager.getCaCertificatePem(listOf("192.168.0.140")))
        manager.createServerSocketFactory(listOf("192.168.0.140"))
        assertEquals(caPem(tlsDir), manager.getCaCertificatePem(listOf("192.168.0.140")))
    }

    @Test
    fun caDownloadMovesToThePreparedCaOnceTheListenerStops(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.createServerSocketFactory(listOf("192.168.0.140"))
        val servedPem = caPem(tlsDir)
        clock.now = chain(tlsDir)[1].notAfter.time - 10L * day
        assertTrue(manager.listenerNeedsRefresh(listOf("192.168.0.140")))

        // The old listener stops and the new one hasn't started (or failed to): hand out the new CA,
        // not the one no listener presents any more.
        manager.clearServed()
        assertNotEquals(servedPem, manager.getCaCertificatePem(listOf("192.168.0.140")))
        assertEquals(caPem(tlsDir), manager.getCaCertificatePem(listOf("192.168.0.140")))
        assertFalse(manager.listenerNeedsRefresh(listOf("192.168.0.140")))
    }

    @Test
    fun unsetClockDatesFromTheLastRealTimeSeen(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.ensureKeystore(listOf("192.168.0.140"))
        val later = realNow + 400L * day
        clock.now = later
        manager.ensureKeystore(listOf("192.168.0.140")) // clock set: remembered

        clock.now = boot2009
        manager.ensureKeystore(listOf("10.0.0.7"))
        val leaf = chain(tlsDir)[0]
        assertTrue(leaf.notBefore.time >= later - day, "leaf notBefore ${leaf.notBefore}")
        assertTrue(leaf.notAfter.time > later + 800L * day)
    }

    @Test
    fun unsetClockStillRenewsACertificateThatRanOutByTheLastRealTimeSeen(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.ensureKeystore(listOf("192.168.0.140"))
        val leaf = chain(tlsDir)[0]
        // Last seen set after the leaf had run out but before the renewal check got to run.
        val dir = tlsDir
        File(dir, "last-real-time.txt").writeText((leaf.notAfter.time + day).toString())

        clock.now = boot2009
        manager.ensureKeystore(listOf("192.168.0.140"))
        val renewed = chain(tlsDir)[0]
        assertNotEquals(leaf, renewed)
        assertTrue(renewed.notAfter.time > leaf.notAfter.time + 365L * day)
    }

    @Test
    fun unsetClockReplacesACaThatRanOutByTheLastRealTimeSeen(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val manager = LocalTlsCertManager(tlsDir, Clock(realNow))
        manager.ensureKeystore(listOf("192.168.0.140"))
        val ca = chain(tlsDir)[1]
        // Last seen set after the CA had run out, but the start that should have renewed it failed.
        File(tlsDir, "last-real-time.txt").writeText((ca.notAfter.time + day).toString())

        val unset = LocalTlsCertManager(tlsDir, Clock(boot2009))
        unset.ensureKeystore(listOf("192.168.0.140"))
        val (leaf, newCa) = chain(tlsDir)
        assertNotEquals(ca, newCa)
        leaf.verify(newCa.publicKey)
        assertTrue(leaf.notBefore.time < leaf.notAfter.time, "leaf ${leaf.notBefore}..${leaf.notAfter}")
        assertTrue(newCa.notAfter.time > ca.notAfter.time)
    }

    @Test
    fun unsetClockKeepsACaStillWithinItsLifetime(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.ensureKeystore(listOf("192.168.0.140"))
        val pem = caPem(tlsDir)
        clock.now = realNow + 400L * day
        manager.ensureKeystore(listOf("192.168.0.140")) // remembered

        clock.now = boot2009
        manager.ensureKeystore(listOf("10.0.0.7"))
        assertEquals(pem, caPem(tlsDir))
    }

    @Test
    fun aClockOnceSetIntoTheFutureDoesntKeepReplacingTheCa(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val clock = Clock(realNow)
        val manager = LocalTlsCertManager(tlsDir, clock)
        manager.ensureKeystore(listOf("192.168.0.140"))
        // One wrong date far in the future gets remembered...
        File(tlsDir, "last-real-time.txt").writeText((realNow + 20L * 365L * day).toString())
        // ...until a set clock reads earlier and corrects it.
        manager.ensureKeystore(listOf("192.168.0.140"))
        val pem = caPem(tlsDir)
        clock.now = boot2009
        manager.ensureKeystore(listOf("192.168.0.140"))
        clock.now = realNow
        manager.ensureKeystore(listOf("192.168.0.140"))
        assertEquals(pem, caPem(tlsDir))
    }

    @Test
    fun caFileThatCantBeReadIsLeftAloneAndTheStartFails(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val manager = LocalTlsCertManager(tlsDir, Clock(realNow))
        manager.ensureKeystore(listOf("192.168.0.140"))
        val caFile = File(tlsDir, "swonal-local-ca.p12")
        val before = caFile.readBytes()
        val pem = caPem(tlsDir)
        try {
            // Windows can't make a file unreadable (setReadable(false) fails), and root still reads it.
            requireHostCapability(caFile.setReadable(false) && !caFile.canRead(), "needs a file setReadable(false) makes unreadable")
            assertThrows(java.io.IOException::class.java) { manager.ensureKeystore(listOf("10.0.0.7")) }
        } finally {
            caFile.setReadable(true)
        }
        assertTrue(before.contentEquals(caFile.readBytes()))
        assertEquals(pem, caPem(tlsDir))
        // Readable again: the same CA signs the new address.
        manager.ensureKeystore(listOf("10.0.0.7"))
        assertEquals(pem, caPem(tlsDir))
    }

    @Test
    fun caFileThatDoesntParseIsReplaced(@TempDir tempDir: File) {
        val tlsDir = File(tempDir, "tls")
        val manager = LocalTlsCertManager(tlsDir, Clock(realNow))
        manager.ensureKeystore(listOf("192.168.0.140"))
        val pem = caPem(tlsDir)
        File(tlsDir, "swonal-local-ca.p12").writeBytes(byteArrayOf(1, 2, 3))
        manager.ensureKeystore(listOf("192.168.0.140"))
        assertNotEquals(pem, caPem(tlsDir))
        chain(tlsDir).let { (leaf, ca) -> leaf.verify(ca.publicKey) }
    }
}
