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
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import org.bouncycastle.util.encoders.Base64 as BcBase64

/**
 * Generates and persists a local self-signed Root CA + LAN server certificate (PKCS#12)
 * for the optional on-device HTTPS Companion listener (:53443).
 *
 * Derives the public PEM and its file digest from the same chain used by the server socket.
 */
class LocalTlsCertManager(private val tlsDir: File) {

    data class Material(
        val socketFactory: SSLServerSocketFactory,
        val caPem: String,
        val caFileSha256: String,
        val renewAfterMillis: Long
    )

    private val keystoreFile = File(tlsDir, "swonal-local-https.p12")
    private val storePassword = "swonal-local-tls".toCharArray()

    @Synchronized
    fun createMaterial(lanIps: List<String>): Material {
        val ks = loadOrRenew(lanIps)
        val chain = ks.getCertificateChain(SERVER_ALIAS)
        val serverOnly = emptyStore().apply {
            setKeyEntry(SERVER_ALIAS, ks.getKey(SERVER_ALIAS, storePassword), storePassword, chain)
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(serverOnly, storePassword)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, SecureRandom())
        val pem = encodePem(chain[1] as X509Certificate)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(pem.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }
        val renewAfter = chain.minOf { (it as X509Certificate).notAfter.time } - DAY_MS
        return Material(ctx.serverSocketFactory, pem, sha256, renewAfter)
    }

    private fun emptyStore(): KeyStore = KeyStore.getInstance("PKCS12").apply { load(null, storePassword) }

    private fun loadOrRenew(lanIps: List<String>): KeyStore {
        val ips = (lanIps + "127.0.0.1").toSortedSet()
        val now = System.currentTimeMillis()
        val existing = if (keystoreFile.exists()) {
            emptyStore().apply { FileInputStream(keystoreFile).use { load(it, storePassword) } }
        } else null
        val chain = existing?.getCertificateChain(SERVER_ALIAS)
        val leaf = chain?.getOrNull(0) as? X509Certificate
        val ca = chain?.getOrNull(1) as? X509Certificate
        val caValid = ca != null && ca.notAfter.time > now + DAY_MS
        val currentIps = leaf?.subjectAlternativeNames?.filter { it[0] == GeneralName.iPAddress }
            ?.map { it[1].toString() }?.toSet()
        if (existing != null && caValid && leaf != null && leaf.notAfter.time > now + DAY_MS && currentIps == ips) {
            return existing
        }

        val rng = SecureRandom()
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, rng) }
        val storedCaKey = existing?.getKey(ROOT_ALIAS, storePassword) as? PrivateKey
        // Legacy stores kept only the CA certificate. Migrate when a new leaf is needed.
        val rootCert: X509Certificate
        val rootKey: PrivateKey
        if (caValid && storedCaKey != null) {
            rootCert = ca
            rootKey = storedCaKey
        } else {
            val pair = kpg.generateKeyPair()
            val name = X500Name("CN=Swonal Local Root CA, O=Swonal")
            val builder = JcaX509v3CertificateBuilder(
                name, serial(rng), Date(now - DAY_MS), Date(now + 10L * 365 * DAY_MS), name, pair.public
            )
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
            rootKey = pair.private
            rootCert = sign(builder, rootKey)
        }
        val pair = kpg.generateKeyPair()
        val builder = JcaX509v3CertificateBuilder(
            X500Name.getInstance(rootCert.subjectX500Principal.encoded), serial(rng),
            Date(now - DAY_MS), Date(minOf(now + 365 * DAY_MS, rootCert.notAfter.time)),
            X500Name("CN=Swonal Tonal Companion, O=Swonal"), pair.public
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
        builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
        val names = listOf(GeneralName(GeneralName.dNSName, "localhost")) +
            ips.map { GeneralName(GeneralName.iPAddress, it) }
        builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(names.toTypedArray()))
        val renewed = emptyStore().apply {
            setKeyEntry(ROOT_ALIAS, rootKey, storePassword, arrayOf(rootCert))
            setKeyEntry(SERVER_ALIAS, pair.private, storePassword, arrayOf(sign(builder, rootKey), rootCert))
        }
        tlsDir.mkdirs()
        val temp = File.createTempFile("tls-", ".p12", tlsDir)
        try {
            FileOutputStream(temp).use {
                renewed.store(it, storePassword)
                it.fd.sync()
            }
            check(temp.renameTo(keystoreFile)) { "Could not replace local TLS keystore" }
        } finally {
            temp.delete()
        }
        return renewed
    }

    private fun serial(rng: SecureRandom) = BigInteger(64, rng).max(BigInteger.ONE)

    private fun sign(builder: JcaX509v3CertificateBuilder, key: PrivateKey): X509Certificate =
        JcaX509CertificateConverter().getCertificate(builder.build(JcaContentSignerBuilder("SHA256withRSA").build(key)))

    private fun encodePem(certificate: X509Certificate): String {
        val base64 = BcBase64.toBase64String(certificate.encoded).chunked(64).joinToString("\n")
        return "-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----\n"
    }

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val SERVER_ALIAS = "swonal"
        private const val ROOT_ALIAS = "swonal-root"
    }
}
