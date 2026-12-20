package com.swonal.kiosk.server

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocketFactory
import org.bouncycastle.util.encoders.Base64 as BcBase64

/**
 * Generates and persists a local self-signed Root CA + LAN server certificate (PKCS#12)
 * for the optional on-device HTTPS Companion listener (:53443).
 *
 * Also exports the Root CA as PEM (`swonal-local-ca.crt`) so mobile browsers can download
 * and trust it via `GET /api/tls/ca.crt` if desired.
 *
 * The Root CA (key + certificate) is kept in its own keystore and reused for as long as it is
 * valid, so a phone that trusted it once keeps trusting the Tonal: when the LAN IP changes or the
 * server certificate nears expiry, only the server certificate is re-issued. (Builds before this
 * one never stored the CA key, so updating from one makes a new CA once.)
 *
 * The Tonal has no battery-backed clock that survives a power cycle: until Android sets the time
 * from the network it reads a date around 2009. While the clock reads earlier than
 * [minPlausibleTimeMs] it is treated as unset: certificates are never judged expired or not yet
 * valid by it (only by the last time the clock was seen set), and a certificate that must be made
 * anyway is dated from the latest time known to be real instead. A boot before Wi-Fi has an address (no LAN IP yet) reuses the existing server
 * certificate rather than replacing it with one that only names 127.0.0.1.
 */
class LocalTlsCertManager(
    private val tlsDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val minPlausibleTimeMs: Long = MIN_PLAUSIBLE_TIME_MS,
) {

    private val keystoreFile = File(tlsDir, "swonal-local-https.p12")
    private val caKeystoreFile = File(tlsDir, "swonal-local-ca.p12")
    private val caCertPemFile = File(tlsDir, "swonal-local-ca.crt")
    private val legacySanStampFile = File(tlsDir, "san-ips.txt")
    private val lastRealTimeFile = File(tlsDir, "last-real-time.txt")
    private val storePassword = "swonal-local-tls".toCharArray()

    /** SHA-256 of the server certificate the running listener presents ([noteServed]). */
    @Volatile
    private var servedFingerprint: String? = null

    /** PEM of the CA that signed the running listener's certificate ([noteServed]). */
    @Volatile
    private var servedCaPem: String? = null

    /** True when the device clock reads a plausible date (it has been set since boot). */
    fun isClockSet(): Boolean = clock() >= minPlausibleTimeMs

    @Synchronized
    fun ensureKeystore(lanIps: List<String>): File {
        tlsDir.mkdirs()
        val now = clock()
        val clockSet = now >= minPlausibleTimeMs
        val wantedIps = (lanIps.map { it.trim() }.filter { it.isNotEmpty() } + LOOPBACK_IP).distinct().sorted()
        if (clockSet) rememberRealTime(now)

        // Builds before #294 never kept the CA's key, so their CA can't sign a new server
        // certificate (and their server certificates lack what iOS needs): they get a new CA once.
        val ca = loadCa()?.takeIf { caUsable(it.cert, now, clockSet) } ?: createCa(referenceTime(now, null))
        val chain = loadServerChain()
        if (chain != null && leafUsable(chain, ca.cert, wantedIps, now, clockSet)) {
            writeCaPemIfStale(ca.cert)
            return keystoreFile
        }
        writeServerKeystore(ca, wantedIps, referenceTime(now, ca.cert))
        return keystoreFile
    }

    /** A server socket factory plus the SHA-256 of the server certificate it presents. */
    class ServerTls(
        val socketFactory: SSLServerSocketFactory,
        val transportFactory: SSLSocketFactory,
        val fingerprint: String?,
        val caPem: String?
    )

    @Synchronized
    fun createServerTls(lanIps: List<String>): ServerTls {
        val ksFile = ensureKeystore(lanIps)
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(ksFile).use { ks.load(it, storePassword) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, storePassword)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, SecureRandom())
        val chain = ks.getCertificateChain(ALIAS)?.map { it as X509Certificate }
        return ServerTls(
            ctx.serverSocketFactory,
            ctx.socketFactory,
            chain?.firstOrNull()?.let(::fingerprint),
            chain?.getOrNull(1)?.let(::toPem)
        )
    }

    /** Trust material from the exact chain used by the listener. */
    class Material(val tls: ServerTls, val caPem: String, val caFileSha256: String) {
        val socketFactory get() = tls.socketFactory
    }

    @Synchronized
    fun createMaterial(lanIps: List<String>): Material {
        val tls = createServerTls(lanIps)
        val pem = checkNotNull(tls.caPem)
        val hash = MessageDigest.getInstance("SHA-256").digest(pem.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return Material(tls, pem, hash)
    }

    /** Records which certificate the running listener presents (call once it has started). */
    fun noteServed(tls: ServerTls) {
        servedFingerprint = tls.fingerprint
        servedCaPem = tls.caPem
    }

    /** Forgets the served certificate once its listener has stopped, so [getCaCertificatePem] hands out the next one. */
    fun clearServed() {
        servedFingerprint = null
        servedCaPem = null
    }

    fun createServerSocketFactory(lanIps: List<String>): SSLServerSocketFactory =
        createServerTls(lanIps).also(::noteServed).socketFactory

    /**
     * True when the listener last recorded by [noteServed] no longer serves the
     * right certificate for [lanIps] (the LAN IP changed, Wi-Fi came up after the listener
     * started, or the certificate was renewed) and should be restarted. Re-issues the server
     * certificate if needed; never replaces a valid Root CA.
     */
    @Synchronized
    fun listenerNeedsRefresh(lanIps: List<String>): Boolean {
        val served = servedFingerprint ?: return false
        ensureKeystore(lanIps)
        val current = loadServerChain()?.firstOrNull()?.let(::fingerprint)
        return current != null && current != served
    }

    /**
     * The Root CA for phones to trust: the one that signed the running listener's certificate, so a
     * CA renewal being prepared is never handed out before the listener presents it. With no
     * listener running yet, the CA the next listener will use.
     */
    @Synchronized
    fun getCaCertificatePem(lanIps: List<String>): String {
        servedCaPem?.let { return it }
        ensureKeystore(lanIps)
        return caCertPemFile.readText()
    }

    // ---------------------------------------------------------------- checks

    private fun caUsable(ca: X509Certificate, now: Long, clockSet: Boolean): Boolean {
        if (ca.basicConstraints < 0) return false
        // Made on an unset clock by an older build (e.g. valid 2009–2019): never usable.
        if (ca.notAfter.time < minPlausibleTimeMs) return false
        // Unset clock: the last real time seen is a lower bound for today (as for the server certificate).
        if (!clockSet) return readRememberedRealTime() < ca.notAfter.time - CA_RENEW_MARGIN_MS
        return ca.notBefore.time <= now && now < ca.notAfter.time - CA_RENEW_MARGIN_MS
    }

    private fun leafUsable(
        chain: List<X509Certificate>,
        ca: X509Certificate,
        wantedIps: List<String>,
        now: Long,
        clockSet: Boolean,
    ): Boolean {
        if (chain.size < 2 || !chain[1].encoded.contentEquals(ca.encoded)) return false
        val leaf = chain[0]
        if (runCatching { leaf.verify(ca.publicKey) }.isFailure) return false
        if (leaf.extendedKeyUsage?.contains(SERVER_AUTH_OID) != true) return false
        return leafTimesAndSansOk(leaf, wantedIps, now, clockSet)
    }

    private fun leafTimesAndSansOk(
        leaf: X509Certificate,
        wantedIps: List<String>,
        now: Long,
        clockSet: Boolean,
    ): Boolean {
        if (leaf.notAfter.time < minPlausibleTimeMs) return false
        if (clockSet && !(leaf.notBefore.time <= now && now < leaf.notAfter.time - LEAF_RENEW_MARGIN_MS)) {
            return false
        }
        // Unset clock: the last real time seen is a lower bound for today, so a certificate that had
        // already (nearly) run out by then is renewed anyway.
        if (!clockSet && readRememberedRealTime() >= leaf.notAfter.time - LEAF_RENEW_MARGIN_MS) return false
        val sanIps = runCatching {
            leaf.subjectAlternativeNames
                ?.filter { (it[0] as? Int) == GeneralName.iPAddress }
                ?.map { it[1].toString() }
                .orEmpty()
                .toSet()
        }.getOrDefault(emptySet())
        // A list with only the loopback address (Wi-Fi not up yet) is covered by any certificate.
        return if (wantedIps == listOf(LOOPBACK_IP)) sanIps.contains(LOOPBACK_IP) else sanIps == wantedIps.toSet()
    }

    /**
     * The time new certificates are dated from: the clock when it is set, otherwise the latest
     * time known to be real (the build floor, a day after the existing CA was made, or the last time
     * the clock was seen set).
     */
    private fun referenceTime(now: Long, ca: X509Certificate?): Long {
        if (now >= minPlausibleTimeMs) return now
        val caFloor = ca?.let { it.notBefore.time + DAY_MS } ?: 0L
        return maxOf(minPlausibleTimeMs, caFloor, readRememberedRealTime())
    }

    /**
     * Last time the clock was seen set, kept to the day so the flash isn't written every minute. A set
     * clock reading earlier than the stored time corrects it (a one-off wrong date, e.g. set by hand).
     */
    private fun rememberRealTime(now: Long) {
        val last = readRememberedRealTime()
        if (now >= last && now - last < DAY_MS) return
        runCatching { writeAtomically(lastRealTimeFile) { out -> out.write(now.toString().toByteArray()) } }
    }

    private fun readRememberedRealTime(): Long =
        runCatching { lastRealTimeFile.readText().trim().toLong() }.getOrDefault(0L)

    // ---------------------------------------------------------------- storage

    private class CaMaterial(val key: PrivateKey, val cert: X509Certificate)

    /**
     * Null when there is no usable CA keystore (none yet, or one that doesn't parse), so a new CA is
     * made. A failure to *read* the file (e.g. out of file descriptors) throws instead: this start
     * fails and the next one tries again, rather than replacing a CA the phone trusts.
     */
    private fun loadCa(): CaMaterial? {
        if (!caKeystoreFile.exists()) return null
        val bytes = caKeystoreFile.readBytes()
        return runCatching {
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(bytes.inputStream(), storePassword)
            val key = ks.getKey(ALIAS_CA, storePassword) as PrivateKey
            val cert = ks.getCertificate(ALIAS_CA) as X509Certificate
            CaMaterial(key, cert)
        }.getOrNull()
    }

    private fun loadServerChain(): List<X509Certificate>? {
        if (!keystoreFile.exists()) return null
        return runCatching {
            val ks = KeyStore.getInstance("PKCS12")
            FileInputStream(keystoreFile).use { ks.load(it, storePassword) }
            ks.getCertificateChain(ALIAS)?.map { it as X509Certificate }
        }.getOrNull()
    }

    private fun createCa(reference: Long): CaMaterial {
        val rng = SecureRandom()
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, rng) }.generateKeyPair()
        val caName = X500Name(CA_DN)
        val builder = JcaX509v3CertificateBuilder(
            caName,
            serial(rng),
            Date(reference - DAY_MS),
            Date(reference + CA_VALIDITY_MS),
            caName,
            pair.public
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, storePassword)
        ks.setKeyEntry(ALIAS_CA, pair.private, storePassword, arrayOf(cert))
        writeAtomically(caKeystoreFile) { out -> ks.store(out, storePassword) }
        writeCaPemIfStale(cert)
        return CaMaterial(pair.private, cert)
    }

    private fun writeServerKeystore(ca: CaMaterial, wantedIps: List<String>, reference: Long) {
        val rng = SecureRandom()
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, rng) }.generateKeyPair()
        val notBefore = reference - DAY_MS
        val notAfter = minOf(notBefore + LEAF_VALIDITY_MS, ca.cert.notAfter.time)
        val builder = JcaX509v3CertificateBuilder(
            X500Name(CA_DN),
            serial(rng),
            Date(notBefore),
            Date(notAfter),
            X500Name("CN=Swonal Tonal Companion, O=Swonal"),
            pair.public
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment)
        )
        // iOS 13+ refuses a TLS server certificate without serverAuth or valid for over 825 days.
        builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
        val sans = mutableListOf(GeneralName(GeneralName.dNSName, "localhost"))
        wantedIps.forEach { sans += GeneralName(GeneralName.iPAddress, it) }
        builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(sans.toTypedArray()))
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(ca.key)
        val leaf = JcaX509CertificateConverter().getCertificate(builder.build(signer))

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, storePassword)
        ks.setKeyEntry(ALIAS, pair.private, storePassword, arrayOf(leaf, ca.cert))
        writeAtomically(keystoreFile) { out -> ks.store(out, storePassword) }
        writeCaPemIfStale(ca.cert)
        legacySanStampFile.delete()
    }

    /** The PEM served at /api/tls/ca.crt must always be the CA that signed the served certificate. */
    private fun writeCaPemIfStale(ca: X509Certificate) {
        val pem = toPem(ca)
        if (runCatching { caCertPemFile.readText() == pem }.getOrDefault(false)) return
        writeAtomically(caCertPemFile) { out -> out.write(pem.toByteArray()) }
    }

    private fun writeAtomically(target: File, write: (FileOutputStream) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            write(out)
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "could not replace ${target.name}" }
        }
    }

    companion object {
        /** 2026-01-01T00:00:00Z: any earlier reading of the clock means it hasn't been set. */
        const val MIN_PLAUSIBLE_TIME_MS = 1_767_225_600_000L

        private const val ALIAS = "swonal"
        private const val ALIAS_CA = "swonal-ca"
        private const val CA_DN = "CN=Swonal Local Root CA, O=Swonal"
        private const val LOOPBACK_IP = "127.0.0.1"
        private const val SERVER_AUTH_OID = "1.3.6.1.5.5.7.3.1"
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val CA_VALIDITY_MS = 10L * 365L * DAY_MS
        private const val LEAF_VALIDITY_MS = 825L * DAY_MS
        private const val CA_RENEW_MARGIN_MS = 30L * DAY_MS
        private const val LEAF_RENEW_MARGIN_MS = 30L * DAY_MS

        private fun serial(rng: SecureRandom): BigInteger = BigInteger(64, rng).abs().max(BigInteger.ONE)

        internal fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

        internal fun toPem(cert: X509Certificate): String {
            val wrapped = BcBase64.toBase64String(cert.encoded).chunked(64).joinToString("\n")
            return "-----BEGIN CERTIFICATE-----\n$wrapped\n-----END CERTIFICATE-----\n"
        }
    }
}
