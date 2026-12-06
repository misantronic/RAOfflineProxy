package com.raofflineproxy.adb

import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

internal class AdbKeyMaterial(val privateKey: PrivateKey, val certificate: X509Certificate) {
    companion object {
        private const val KEY_FILE = "adb_key.pk8"
        private const val CERT_FILE = "adb_cert.der"
        private const val SUBJECT = "CN=RAOfflineProxy"

        fun loadOrCreate(directory: File, now: Long = System.currentTimeMillis()): AdbKeyMaterial {
            load(directory)?.let { return it }
            val created = generate(now)
            directory.mkdirs()
            writePrivate(File(directory, KEY_FILE), created.privateKey.encoded)
            writePrivate(File(directory, CERT_FILE), created.certificate.encoded)
            return created
        }

        fun delete(directory: File) {
            File(directory, KEY_FILE).delete()
            File(directory, CERT_FILE).delete()
        }

        fun load(directory: File): AdbKeyMaterial? {
            val keyFile = File(directory, KEY_FILE)
            val certFile = File(directory, CERT_FILE)
            if (!keyFile.isFile || !certFile.isFile) return null
            return runCatching {
                val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                AdbKeyMaterial(key, cert)
            }.getOrNull()
        }

        fun generate(now: Long): AdbKeyMaterial {
            val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.generateKeyPair()
            val algorithm = AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption, DERNull.INSTANCE)
            val name = X500Name(SUBJECT)
            val tbs = V3TBSCertificateGenerator().apply {
                setSerialNumber(ASN1Integer(BigInteger(63, SecureRandom())))
                setIssuer(name)
                setSubject(name)
                setStartDate(Time(Date(now - TimeUnit.DAYS.toMillis(1))))
                setEndDate(Time(Date(now + TimeUnit.DAYS.toMillis(365L * 30))))
                setSignature(algorithm)
                setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(keyPair.public.encoded))
            }.generateTBSCertificate()
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(keyPair.private)
                update(tbs.encoded)
                sign()
            }
            val der = DERSequence(ASN1EncodableVector().apply {
                add(tbs)
                add(algorithm)
                add(DERBitString(signature))
            }).encoded
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            return AdbKeyMaterial(keyPair.private, cert)
        }

        private fun writePrivate(file: File, bytes: ByteArray) {
            file.writeBytes(bytes)
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
    }
}
