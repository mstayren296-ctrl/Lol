package com.example

import android.content.Context
import android.content.Intent
import android.security.KeyChain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Generates and manages a local developer Root CA certificate for testing debug builds.
 * Provides standard Android KeyChain installation via KeyChain.createInstallIntent().
 */
object DebugCertificateManager {

    private const val CA_KEYSTORE_NAME = "local_debug_ca.p12"
    private const val CA_CERT_PEM_NAME = "local_debug_ca.crt"
    private const val CA_ALIAS = "local_debug_ca"
    private val CA_PASSWORD = "debug_cert_pass".toCharArray()

    suspend fun getOrCreateDebugCaCertificate(context: Context): Result<Pair<X509Certificate, PrivateKey>> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.filesDir, "debug_ca").apply { mkdirs() }
            val ksFile = File(dir, CA_KEYSTORE_NAME)

            if (ksFile.exists()) {
                try {
                    val ks = KeyStore.getInstance("PKCS12")
                    FileInputStream(ksFile).use { ks.load(it, CA_PASSWORD) }
                    val cert = ks.getCertificate(CA_ALIAS) as? X509Certificate
                    val key = ks.getKey(CA_ALIAS, CA_PASSWORD) as? PrivateKey
                    if (cert != null && key != null) {
                        return@runCatching cert to key
                    }
                } catch (_: Exception) {
                    ksFile.delete()
                }
            }

            val bcProvider = BouncyCastleProvider()
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048, SecureRandom())
            val keyPair = kpg.generateKeyPair()

            val now = System.currentTimeMillis()
            val notBefore = Date(now - 24L * 60L * 60L * 1000L)
            val notAfter = Date(now + 10L * 365L * 24L * 60L * 60L * 1000L)
            val serial = BigInteger(64, SecureRandom()).abs()
            val subject = X500Name("CN=APK Extractor Local Debug CA, O=APK Extractor Dev, C=US")

            val certBuilder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public
            )
            certBuilder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            certBuilder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))

            val signer = JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(bcProvider)
                .build(keyPair.private)
            val certHolder = certBuilder.build(signer)
            val certificate = JcaX509CertificateConverter()
                .setProvider(bcProvider)
                .getCertificate(certHolder)

            val ks = KeyStore.getInstance("PKCS12")
            ks.load(null, CA_PASSWORD)
            ks.setKeyEntry(CA_ALIAS, keyPair.private, CA_PASSWORD, arrayOf(certificate))
            FileOutputStream(ksFile).use { ks.store(it, CA_PASSWORD) }

            val pemFile = File(dir, CA_CERT_PEM_NAME)
            pemFile.writeBytes(certificate.encoded)

            certificate to keyPair.private
        }
    }

    suspend fun getCertificateDerBytes(context: Context): ByteArray? = withContext(Dispatchers.IO) {
        val cert = getOrCreateDebugCaCertificate(context).getOrNull()?.first
        cert?.encoded
    }

    suspend fun exportCertificateToPublic(context: Context): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cert = getOrCreateDebugCaCertificate(context).getOrThrow().first
            val outDir = ApkUtils.getPublicExtractorDir(context).apply { mkdirs() }
            val outFile = File(outDir, "local_debug_ca.crt")
            outFile.writeBytes(cert.encoded)
            val configFile = File(outDir, "network_security_config.xml")
            configFile.writeText(getNetworkSecurityConfigSample(), Charsets.UTF_8)
            outFile.absolutePath
        }
    }

    suspend fun buildKeyChainInstallIntent(context: Context): Intent? {
        val certBytes = getCertificateDerBytes(context) ?: return null
        return KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_CERTIFICATE, certBytes)
            putExtra(KeyChain.EXTRA_NAME, "APK_Extractor_Debug_CA")
        }
    }

    fun getNetworkSecurityConfigSample(): String {
        return """
            <!-- Add to your Android App res/xml/network_security_config.xml for debug builds: -->
            <network-security-config>
                <debug-overrides>
                    <trust-anchors>
                        <!-- Trust user-installed CA certificates on debug builds -->
                        <certificates src="user" />
                    </trust-anchors>
                </debug-overrides>
            </network-security-config>
        """.trimIndent()
    }
}
