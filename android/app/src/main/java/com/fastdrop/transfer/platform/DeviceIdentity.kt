package com.fastdrop.transfer.platform

import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.fastdrop.transfer.protocol.TransportSecurity
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

object DeviceIdentity {
    private const val alias = "fastdrop.identity.v3"
    fun reset() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
    }
    // Session-only fallback. No export, persistence or silent replacement of a trusted key.
    fun temporary(): TransportSecurity {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val name = X500Name("CN=CrossDrop Temporary")
        val algorithm = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val body = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(1L))
            setSignature(algorithm)
            setSubject(name)
            setIssuer(name)
            setStartDate(Time(Date(0)))
            setEndDate(Time(Date(4102444800000L)))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
        }.generateTBSCertificate()
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(pair.private)
            update(body.getEncoded("DER"))
        }.sign()
        val encoded = DERSequence(arrayOf<ASN1Encodable>(body,algorithm,DERBitString(signature))).encoded
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(encoded.inputStream()) as X509Certificate
        cert.verify(pair.public)
        return TransportSecurity(pair.private,cert)
    }

    fun load(): TransportSecurity {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=CrossDrop"))
                .setCertificateNotBefore(Date(0L))
                .setCertificateNotAfter(Date(4102444800000L))
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(spec)
                generateKeyPair()
            }
        }
        val pair = store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
        val certificate = pair.certificate as java.security.cert.X509Certificate
        certificate.verify(certificate.publicKey)
        val probe = java.security.Signature.getInstance("SHA256withECDSA")
        probe.initSign(pair.privateKey)
        probe.update(certificate.encoded)
        val proof = probe.sign()
        probe.initVerify(certificate)
        probe.update(certificate.encoded)
        check(probe.verify(proof))
        return TransportSecurity(pair.privateKey, certificate)
    }
}
