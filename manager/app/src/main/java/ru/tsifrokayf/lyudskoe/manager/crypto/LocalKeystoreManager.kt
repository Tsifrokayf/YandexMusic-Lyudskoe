package ru.tsifrokayf.lyudskoe.manager.crypto

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Generates and persists a local on-device RSA-2048 signing identity in PKCS12 format.
 * Reusing the same local key ensures seamless updates of patched Yandex Music without losing
 * the user's login session, cache, or local likes.
 */
class LocalKeystoreManager(private val context: Context) {

    data class SigningIdentity(
        val privateKey: PrivateKey,
        val certificate: X509Certificate,
        val certSha256: String
    )

    private val keystoreFile: File
        get() = File(context.filesDir, "lyudskoe_local.p12")

    private val password = "lyudskoe_local_signing_key".toCharArray()
    private val alias = "lyudskoe"

    @Synchronized
    fun getOrCreateIdentity(): SigningIdentity {
        val ks = KeyStore.getInstance("PKCS12")
        if (keystoreFile.exists()) {
            FileInputStream(keystoreFile).use { ks.load(it, password) }
            val key = ks.getKey(alias, password) as? PrivateKey
            val cert = ks.getCertificate(alias) as? X509Certificate
            if (key != null && cert != null) {
                return SigningIdentity(key, cert, sha256Hex(cert.encoded))
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val pair = kpg.generateKeyPair()
        val cert = buildSelfSignedX509(pair.public.encoded, pair.private)

        ks.load(null, password)
        ks.setKeyEntry(alias, pair.private, password, arrayOf(cert))
        FileOutputStream(keystoreFile).use { ks.store(it, password) }

        return SigningIdentity(pair.private, cert, sha256Hex(cert.encoded))
    }

    fun getLocalCertSha256OrNull(): String? {
        if (!keystoreFile.exists()) return null
        return runCatching { getOrCreateIdentity().certSha256 }.getOrNull()
    }

    private fun buildSelfSignedX509(publicKeySpkiDer: ByteArray, privateKey: PrivateKey): X509Certificate {
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)
        val notBefore = Date(System.currentTimeMillis() - 86_400_000L)
        val notAfter = Date(System.currentTimeMillis() + 25L * 365L * 86_400_000L)

        // AlgorithmIdentifier: sha256WithRSAEncryption (1.2.840.113549.1.1.11) + NULL
        val sha256WithRsaAlgId = derSequence(
            derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 11)),
            byteArrayOf(0x05, 0x00)
        )

        // X.500 Name: CN=Lyudskoe Local, O=Tsifrokayf
        val subjectAndIssuer = derSequence(
            derSet(
                derSequence(
                    derOid(intArrayOf(2, 5, 4, 3)), // CN
                    derUtf8String("Lyudskoe Local")
                )
            ),
            derSet(
                derSequence(
                    derOid(intArrayOf(2, 5, 4, 10)), // O
                    derUtf8String("Tsifrokayf")
                )
            )
        )

        val validity = derSequence(
            derGeneralizedTime(notBefore),
            derGeneralizedTime(notAfter)
        )

        // TBSCertificate (v3)
        val versionV3 = derExplicitTag(0, derInteger(BigInteger.valueOf(2)))
        val tbsCertificate = derSequence(
            versionV3,
            derInteger(serial),
            sha256WithRsaAlgId,
            subjectAndIssuer,
            validity,
            subjectAndIssuer,
            publicKeySpkiDer
        )

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(tbsCertificate)
        val signatureBytes = signer.sign()

        val fullCertDer = derSequence(
            tbsCertificate,
            sha256WithRsaAlgId,
            derBitString(signatureBytes)
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, len: Int) {
        if (len < 0x80) {
            out.write(len)
        } else {
            val bytes = mutableListOf<Int>()
            var rem = len
            while (rem > 0) {
                bytes.add(0, rem and 0xFF)
                rem = rem ushr 8
            }
            out.write(0x80 or bytes.size)
            for (b in bytes) out.write(b)
        }
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return derTag(0x30, out.toByteArray())
    }

    private fun derSet(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return derTag(0x31, out.toByteArray())
    }

    private fun derExplicitTag(tagNum: Int, inner: ByteArray): ByteArray =
        derTag(0xA0 or tagNum, inner)

    private fun derInteger(value: BigInteger): ByteArray =
        derTag(0x02, value.toByteArray())

    private fun derUtf8String(text: String): ByteArray =
        derTag(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derBitString(bytes: ByteArray): ByteArray {
        val payload = ByteArray(bytes.size + 1)
        payload[0] = 0 // unused bits
        System.arraycopy(bytes, 0, payload, 1, bytes.size)
        return derTag(0x03, payload)
    }

    private fun derGeneralizedTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val enc = mutableListOf<Int>()
            enc.add(v and 0x7F)
            v = v ushr 7
            while (v > 0) {
                enc.add(0, (v and 0x7F) or 0x80)
                v = v ushr 7
            }
            for (b in enc) out.write(b)
        }
        return derTag(0x06, out.toByteArray())
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
