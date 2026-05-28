package com.example.networktoolkit

import android.util.Log
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.*
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileReader
import java.io.StringReader
import java.math.BigInteger
import java.security.cert.CertificateFactory
import java.security.KeyPair
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.util.*
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.security.auth.x500.X500Principal

class CertGenerator(
    private val caCertPath: String,
    private val caKeyPath: String,
    private val cacheSize: Int = 100
) {
    companion object {
        private const val TAG = "CertGen"
    }

    private data class CachedCert(
        val cert: X509Certificate,
        val keyPair: KeyPair
    )

    private val lock = ReentrantReadWriteLock()
    private val generatingHosts = HashMap<String, java.util.concurrent.CountDownLatch>()
    private val generatingLock = Object()
    private var caCert: X509Certificate? = null
    private var caKeyPair: KeyPair? = null
    private val cache = LinkedHashMap<String, CachedCert>(cacheSize, 0.75f, true) // LRU
    private val secureRandom = SecureRandom()

    init {
        // Replace Android's stripped Bouncy Castle with the full version
        Security.removeProvider("BC")
        Security.insertProviderAt(BouncyCastleProvider(), 1)

        // Load CA certificate and key
        loadCA()
    }

    private fun loadCA() {
        try {
            val caCertFile = File(caCertPath)
            if (!caCertFile.exists()) {
                AppLogger.log(TAG, "CA certificate file not found: $caCertPath")
                return
            }

            val caKeyFile = File(caKeyPath)
            if (!caKeyFile.exists()) {
                AppLogger.log(TAG, "CA key file not found: $caKeyPath")
                return
            }

            AppLogger.log(TAG, "Loading CA cert from: $caCertPath (${caCertFile.length()} bytes)")
            AppLogger.log(TAG, "Loading CA key from: $caKeyPath (${caKeyFile.length()} bytes)")

            // Load CA certificate - try PEM first, then DER
            caCert = loadCertificate(caCertFile)
            if (caCert == null) {
                AppLogger.log(TAG, "Failed to parse CA certificate from: $caCertPath")
                return
            }

            // Load CA private key - try PEM first, then DER
            caKeyPair = loadPrivateKey(caKeyFile)
            if (caKeyPair == null) {
                AppLogger.log(TAG, "Failed to parse CA private key from: $caKeyPath")
                return
            }

            AppLogger.log(TAG, "CA loaded successfully: subject=${caCert!!.subjectDN}")
        } catch (e: Exception) {
            AppLogger.log(TAG, "Error loading CA: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun loadCertificate(file: File): X509Certificate? {
        val rawContent = file.readText()
        // Strip UTF-8 BOM if present
        val content = rawContent.trimStart('\uFEFF').trim()
        AppLogger.log(TAG, "Cert file first 60 chars: [${content.take(60)}]")

        // Try PEM format (with headers)
        if (content.contains("-----BEGIN")) {
            try {
                val pemParser = PEMParser(StringReader(content))
                val obj = pemParser.readObject()
                pemParser.close()
                if (obj is X509CertificateHolder) {
                    val cert = JcaX509CertificateConverter()
                        .setProvider("BC")
                        .getCertificate(obj)
                    AppLogger.log(TAG, "Loaded cert via PEM parser")
                    return cert
                }
                AppLogger.log(TAG, "PEM cert parse returned: ${obj?.javaClass?.simpleName ?: "null"}")
            } catch (e: Exception) {
                AppLogger.log(TAG, "PEM cert parse failed: ${e.message}")
            }
        }

        // Try CertificateFactory with the raw file bytes (handles both PEM and DER)
        try {
            ByteArrayInputStream(file.readBytes()).use { bis ->
                val cf = CertificateFactory.getInstance("X.509", "BC")
                val cert = cf.generateCertificate(bis) as? X509Certificate
                if (cert != null) {
                    AppLogger.log(TAG, "Loaded cert via CertificateFactory")
                    return cert
                }
            }
        } catch (e: Exception) {
            AppLogger.log(TAG, "CertificateFactory parse failed: ${e.message}")
        }

        // Try raw base64 (no PEM headers) - decode and parse as DER
        try {
            val base64Content = content
                .replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replace("\\s".toRegex(), "")
            val decoded = android.util.Base64.decode(base64Content, android.util.Base64.DEFAULT)
            ByteArrayInputStream(decoded).use { bis ->
                val cf = CertificateFactory.getInstance("X.509", "BC")
                val cert = cf.generateCertificate(bis) as? X509Certificate
                if (cert != null) {
                    AppLogger.log(TAG, "Loaded cert via raw base64 decode")
                    return cert
                }
            }
        } catch (e: Exception) {
            AppLogger.log(TAG, "Base64 cert decode failed: ${e.message}")
        }

        return null
    }

    private fun loadPrivateKey(file: File): KeyPair? {
        val rawContent = file.readText()
        val content = rawContent.trimStart('\uFEFF').trim()
        AppLogger.log(TAG, "Key file first 60 chars: [${content.take(60)}]")

        // Try PEM format (with headers)
        if (content.contains("-----BEGIN")) {
            try {
                val pemParser = PEMParser(StringReader(content))
                val obj = pemParser.readObject()
                pemParser.close()
                when (obj) {
                    is PEMKeyPair -> {
                        AppLogger.log(TAG, "Loaded key via PEM parser (PEMKeyPair)")
                        return JcaPEMKeyConverter().setProvider("BC").getKeyPair(obj)
                    }
                    is PrivateKeyInfo -> {
                        val privKey = JcaPEMKeyConverter().setProvider("BC").getPrivateKey(obj)
                        AppLogger.log(TAG, "Loaded key via PEM parser (PrivateKeyInfo)")
                        return KeyPair(null, privKey)
                    }
                    else -> {
                        AppLogger.log(TAG, "PEM key parse returned: ${obj?.javaClass?.simpleName ?: "null"}")
                    }
                }
            } catch (e: Exception) {
                AppLogger.log(TAG, "PEM key parse failed: ${e.message}")
            }
        }

        // Try raw base64 decode as PKCS#8
        try {
            val base64Content = content
                .replace(Regex("-----BEGIN [^-]+-----"), "")
                .replace(Regex("-----END [^-]+-----"), "")
                .replace("\\s".toRegex(), "")
            val decoded = android.util.Base64.decode(base64Content, android.util.Base64.DEFAULT)
            val keyInfo = PrivateKeyInfo.getInstance(decoded)
            val privKey = JcaPEMKeyConverter().setProvider("BC").getPrivateKey(keyInfo)
            AppLogger.log(TAG, "Loaded key via raw base64 PKCS8 decode")
            return KeyPair(null, privKey)
        } catch (e: Exception) {
            AppLogger.log(TAG, "Base64 PKCS8 key decode failed: ${e.message}")
        }

        // Try raw base64 decode as traditional RSA key
        try {
            val base64Content = content
                .replace(Regex("-----BEGIN [^-]+-----"), "")
                .replace(Regex("-----END [^-]+-----"), "")
                .replace("\\s".toRegex(), "")
            val decoded = android.util.Base64.decode(base64Content, android.util.Base64.DEFAULT)
            val keySpec = java.security.spec.PKCS8EncodedKeySpec(decoded)
            val kf = java.security.KeyFactory.getInstance("RSA", "BC")
            val privKey = kf.generatePrivate(keySpec)
            AppLogger.log(TAG, "Loaded key via KeyFactory RSA")
            return KeyPair(null, privKey)
        } catch (e: Exception) {
            AppLogger.log(TAG, "RSA KeyFactory decode failed: ${e.message}")
        }

        return null
    }

    fun isReady(): Boolean = caCert != null && caKeyPair != null

    fun getCertForHostname(
        hostname: String,
        serverCert: X509Certificate? = null
    ): Pair<X509Certificate, KeyPair>? {
        if (caCert == null || caKeyPair == null) {
            AppLogger.log(TAG, "CA not loaded, cannot generate cert for $hostname")
            return null
        }

        // Check cache first
        lock.readLock().lock()
        val cached = cache[hostname]
        lock.readLock().unlock()

        if (cached != null) {
            AppLogger.log(TAG, "Cache hit for $hostname (${cache.size}/${cacheSize})")
            return Pair(cached.cert, cached.keyPair)
        }

        // Coordinate: only one thread generates per hostname, others wait
        var latch: java.util.concurrent.CountDownLatch? = null
        var iAmGenerator = false
        synchronized(generatingLock) {
            // Re-check cache under lock
            lock.readLock().lock()
            val cachedAgain = cache[hostname]
            lock.readLock().unlock()
            if (cachedAgain != null) {
                AppLogger.log(TAG, "Cache hit for $hostname (${cache.size}/${cacheSize})")
                return Pair(cachedAgain.cert, cachedAgain.keyPair)
            }

            latch = generatingHosts[hostname]
            if (latch == null) {
                // I'm the one who will generate
                latch = java.util.concurrent.CountDownLatch(1)
                generatingHosts[hostname] = latch!!
                iAmGenerator = true
            }
        }

        if (!iAmGenerator) {
            // Wait for the generator thread to finish
            try { latch!!.await(15, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
            // Now check cache
            lock.readLock().lock()
            val result = cache[hostname]
            lock.readLock().unlock()
            if (result != null) {
                AppLogger.log(TAG, "Cache hit for $hostname (after wait) (${cache.size}/${cacheSize})")
                return Pair(result.cert, result.keyPair)
            }
            return null
        }

        // I am the generator
        AppLogger.log(TAG, "Generating cert for $hostname")
        val generated = try {
            generateCert(hostname, serverCert)
        } finally {
            synchronized(generatingLock) {
                generatingHosts.remove(hostname)
            }
            latch!!.countDown()
        }

        if (generated == null) return null

        lock.writeLock().lock()
        try {
            // Evict LRU if full
            if (cache.size >= cacheSize) {
                val oldest = cache.iterator().next().key
                cache.remove(oldest)
                AppLogger.log(TAG, "Evicted $oldest from cache")
            }
            cache[hostname] = generated
        } finally {
            lock.writeLock().unlock()
        }

        return Pair(generated.cert, generated.keyPair)
    }

    private fun generateKeyPair(): KeyPair? {
        return try {
            val keyGen = java.security.KeyPairGenerator.getInstance("RSA")
            keyGen.initialize(2048, secureRandom)
            keyGen.generateKeyPair()
        } catch (e: Exception) {
            AppLogger.log(TAG, "Error generating key pair: ${e.message}")
            null
        }
    }

    private fun generateCert(hostname: String, serverCert: X509Certificate?): CachedCert? {
        return try {
            val keyPair = generateKeyPair() ?: return null

            // Generate random serial
            val serial = BigInteger(160, secureRandom)

            // Validity: backdate notBefore by 5 minutes for clock-skew tolerance between devices
            val now = Date()
            val notBefore = Date(now.time - 5L * 60 * 1000)
            val notAfter = Date(now.time + 365L * 24 * 60 * 60 * 1000)

            // Subject: CN=hostname
            val subject = X500Name("CN=$hostname")

            // Issuer: use exact ASN.1 encoding from CA cert to ensure chain validation works
            val issuer = X500Name.getInstance(caCert!!.subjectX500Principal.encoded)

            // Build certificate
            val builder = JcaX509v3CertificateBuilder(
                issuer,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public
            )

            // Add extensions
            val extUtils = JcaX509ExtensionUtils()

            // Authority Key Identifier
            builder.addExtension(
                Extension.authorityKeyIdentifier,
                false,
                extUtils.createAuthorityKeyIdentifier(caCert!!)
            )

            // Subject Key Identifier
            builder.addExtension(
                Extension.subjectKeyIdentifier,
                false,
                extUtils.createSubjectKeyIdentifier(keyPair.public)
            )

            // Basic Constraints
            builder.addExtension(
                Extension.basicConstraints,
                true,
                BasicConstraints(false)
            )

            // Key Usage
            builder.addExtension(
                Extension.keyUsage,
                true,
                KeyUsage(
                    KeyUsage.digitalSignature or
                    KeyUsage.keyEncipherment or
                    KeyUsage.dataEncipherment
                )
            )

            // Extended Key Usage
            builder.addExtension(
                Extension.extendedKeyUsage,
                false,
                ExtendedKeyUsage(arrayOf(KeyPurposeId.id_kp_serverAuth))
            )

            // Subject Alternative Names
            val sanList = mutableListOf<GeneralName>()

            // Always add hostname
            sanList.add(GeneralName(GeneralName.dNSName, hostname))

            // Copy SANs from server cert if available
            if (serverCert != null) {
                try {
                    val altNames = serverCert.subjectAlternativeNames
                    if (altNames != null) {
                        for (entry in altNames) {
                            if (entry.size < 2) continue
                            val type = (entry[0] as? Int) ?: continue
                            val value = entry[1] ?: continue

                            when (type) {
                                GeneralName.dNSName -> sanList.add(GeneralName(GeneralName.dNSName, value.toString()))
                                GeneralName.iPAddress -> sanList.add(GeneralName(GeneralName.iPAddress, value.toString()))
                            }
                        }
                    }
                } catch (e: Exception) {
                    AppLogger.log(TAG, "Could not copy SANs: ${e.message}")
                }
            }

            if (sanList.isNotEmpty()) {
                val subjectAltName = GeneralNames(sanList.toTypedArray())
                builder.addExtension(
                    Extension.subjectAlternativeName,
                    false,
                    subjectAltName
                )
            }

            // Sign certificate with CA private key
            val signerBuilder = JcaContentSignerBuilder("SHA256WithRSAEncryption")
                .setProvider("BC")
            val signer = signerBuilder.build(caKeyPair!!.private)

            val certHolder = builder.build(signer)
            val cert = JcaX509CertificateConverter()
                .setProvider("BC")
                .getCertificate(certHolder)
            CachedCert(cert, keyPair)
        } catch (e: Exception) {
            AppLogger.log(TAG, "Error generating cert for $hostname: ${e.message}")
            e.printStackTrace()
            null
        }
    }

    fun getCACertificate(): X509Certificate? = caCert

    fun getCacheCount(): Int {
        lock.readLock().lock()
        val count = cache.size
        lock.readLock().unlock()
        return count
    }

    fun shutdown() {
        lock.writeLock().lock()
        try {
            cache.clear()
            caCert = null
            caKeyPair = null
        } finally {
            lock.writeLock().unlock()
        }
        AppLogger.log(TAG, "CertGenerator shut down")
    }
}
