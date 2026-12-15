/*
 * Copyright (C) 2026 ChromaWay AB. See LICENSE for license information.
 */

package net.postchain.rell.base.lib

import net.postchain.crypto.CURVE
import net.postchain.crypto.HALF_CURVE_ORDER
import net.postchain.crypto.Signature as PostchainSignature
import net.postchain.rell.base.lmodel.dsl.Ld_NamespaceDsl
import net.postchain.rell.base.runtime.PostchainGtvUtils
import net.postchain.rell.base.runtime.Rt_BooleanValue
import net.postchain.rell.base.runtime.Rt_ByteArrayValue
import net.postchain.rell.base.runtime.Rt_Exception
import net.postchain.rell.base.runtime.Rt_TextValue
import net.postchain.rell.base.runtime.utils.Rt_Utils
import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.jcajce.spec.ContextParameterSpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Security
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Rell binding for the Postchain ML-DSA-65 verifier and the secp256k1 hybrids of PQ signature spec v1.
 *
 * Follows the Chromia PQ signature spec v1, like Postchain, FT4 and the TypeScript SDK.
 * - `ml-dsa-65` matches Postchain `MlDsa65CryptoSystem`: pure ML-DSA over the 32-byte digest,
 *   empty FIPS 204 context.
 * - `hybrid-secp256k1-mldsa65` matches the FT4 envelope. With D = "chromia-pqc-v1:hybrid-secp256k1-mldsa65"
 *   and d' = SHA-256(D || digest), secp256k1 must verify d' and ML-DSA-65 must verify d' with the
 *   FIPS 204 context set to D. A digest tag is not a signature.
 * - The hybrids registered after it use the same construction with D = "chromia-pqc-v1:<algorithm id>" and
 *   their own id byte: `hybrid-secp256k1-slhdsa-sha2-192f` (0x03, the validator backup),
 *   `hybrid-secp256k1-slhdsa-sha2-192s` (0x04), `hybrid-secp256k1-mldsa87` (0x05, NIST category 5),
 *   `hybrid-secp256k1-slhdsa-sha2-256s` (0x06, NIST category 5) and `hybrid-secp256k1-slhdsa-sha2-256f` (0x07,
 *   NIST category 5, the category 5 validator backup). Their post-quantum half is pure FIPS 205
 *   SLH-DSA or FIPS 204 ML-DSA-87 with the context set to D. They match Postchain `HybridSecp256k1PqHybrid`.
 *
 * This does not replace secp256k1 consensus. The object is public so that conformance tests
 * (NIST ACVP, cross-implementation vectors) can reach [verifyMlDsa65Message].
 */
object Lib_Crypto_Pqc {
    private const val PROVIDER = "BC"
    private const val ALGORITHM = "ML-DSA"
    private const val SCHEME_ID = "ml-dsa-65"
    private const val HYBRID_ID = "hybrid-secp256k1-mldsa65"
    private const val MAX_CONTEXT_BYTES = 255
    private const val DIGEST_BYTES = 32
    private const val SECP_PUB_BYTES = 33
    private const val SECP_SIG_BYTES = 64

    /** FIPS 204 Table 2, same sizes measured against BouncyCastle 1.87. */
    private const val SPKI_BYTES = 1974
    private const val SIGNATURE_BYTES = 3309

    private val OID = NISTObjectIdentifiers.id_ml_dsa_65

    /**
     * A secp256k1 hybrid of spec v1: id byte, JCA algorithm and OID of the post-quantum half, its X.509 SPKI size
     * and its signature size (FIPS 204 / FIPS 205 Table 2, measured against BouncyCastle 1.87).
     */
    class SecpHybrid(
        val id: String,
        idByte: Int,
        val jcaAlgorithm: String,
        val oid: ASN1ObjectIdentifier,
        val pqSpkiBytes: Int,
        val pqSignatureBytes: Int,
    ) {
        val header: ByteArray = byteArrayOf(0x50, 0x51, 0x01, idByte.toByte())
        val domain: ByteArray = "chromia-pqc-v1:$id".toByteArray(Charsets.US_ASCII)
        val pubkeyBytes: Int = 4 + 2 + SECP_PUB_BYTES + 2 + pqSpkiBytes
        val signatureBytes: Int = 4 + 2 + SECP_SIG_BYTES + 2 + pqSignatureBytes
    }

    /** Every registered secp256k1 hybrid, by algorithm id. Id bytes are never reused. */
    val SECP_HYBRIDS: Map<String, SecpHybrid> = listOf(
        SecpHybrid(HYBRID_ID, 0x02, ALGORITHM, OID, SPKI_BYTES, SIGNATURE_BYTES),
        SecpHybrid("hybrid-secp256k1-slhdsa-sha2-192f", 0x03, "SLH-DSA", NISTObjectIdentifiers.id_slh_dsa_sha2_192f, 66, 35664),
        SecpHybrid("hybrid-secp256k1-slhdsa-sha2-192s", 0x04, "SLH-DSA", NISTObjectIdentifiers.id_slh_dsa_sha2_192s, 66, 16224),
        SecpHybrid("hybrid-secp256k1-mldsa87", 0x05, ALGORITHM, NISTObjectIdentifiers.id_ml_dsa_87, 2614, 4627),
        SecpHybrid("hybrid-secp256k1-slhdsa-sha2-256s", 0x06, "SLH-DSA", NISTObjectIdentifiers.id_slh_dsa_sha2_256s, 82, 29792),
        SecpHybrid("hybrid-secp256k1-slhdsa-sha2-256f", 0x07, "SLH-DSA", NISTObjectIdentifiers.id_slh_dsa_sha2_256f, 82, 49856),
    ).associateBy { it.id }

    fun register(dsl: Ld_NamespaceDsl) = with(dsl) {
        function("pqc_verify_signature", result = "boolean", pure = true, since = "0.17.0") {
            """
                Verify an ML-DSA-65 signature, or a hybrid secp256k1 + post-quantum signature, over a 32-byte digest.

                `ml-dsa-65` requires the canonical 1,974-byte SPKI and a 3,309-byte signature.
                `hybrid-secp256k1-mldsa65` requires the 2,015-byte FT4 envelope and a 3,381-byte envelope.
                `hybrid-secp256k1-slhdsa-sha2-192f` and `-192s` (107-byte key; 35,736 / 16,296-byte signature),
                `hybrid-secp256k1-mldsa87` (2,655 / 4,699 bytes), `hybrid-secp256k1-slhdsa-sha2-256s`
                (123 / 29,864 bytes) and `hybrid-secp256k1-slhdsa-sha2-256f` (123 / 49,928 bytes) use the same
                envelope with their own id byte.
                Both hybrid halves must verify the domain digest; the post-quantum half uses the domain string as its
                FIPS 204 / FIPS 205 context. A SHA-256 tag is rejected. An unknown algorithm is an error.
                secp256k1-only signatures still use `verify_signature()`.
            """.comment()
            val data_hash by param(Rt_ByteArrayValue, comment = "the 32-byte digest that was signed")
            val pubkey by param(Rt_ByteArrayValue, comment = "the ML-DSA-65 public key, or the hybrid envelope")
            val signature by param(Rt_ByteArrayValue, comment = "the ML-DSA-65 signature, or the hybrid envelope")
            val algorithm by param(Rt_TextValue, comment = "ml-dsa-65 or a hybrid-secp256k1-* algorithm id")
            body(Rt_BooleanValue) {
                Rt_Utils.check(data_hash.value.size == DIGEST_BYTES) {
                    "fn:crypto.pqc_verify_signature:datahash_size:${data_hash.value.size}" to
                        "Wrong size of data hash: ${data_hash.value.size} instead of $DIGEST_BYTES"
                }
                val hybrid = SECP_HYBRIDS[algorithm.value]
                when {
                    algorithm.value == SCHEME_ID -> verifyMlDsa65(data_hash.value, pubkey.value, signature.value)
                    hybrid != null -> verifySecpHybrid(hybrid, data_hash.value, pubkey.value, signature.value)
                    else -> throw Rt_Exception.common(
                        "fn:crypto.pqc_verify_signature:unknown_algorithm:${algorithm.value}",
                        "Unsupported PQC algorithm: ${algorithm.value}",
                    )
                }
            }
        }
    }

    fun verifyHybrid(dataHash: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean =
        verifySecpHybrid(SECP_HYBRIDS.getValue(HYBRID_ID), dataHash, pubkey, signature)

    /** Strict AND of both halves of [hybrid]; `false` for anything malformed. */
    fun verifySecpHybrid(hybrid: SecpHybrid, dataHash: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean {
        if (dataHash.size != DIGEST_BYTES) return false
        if (pubkey.size != hybrid.pubkeyBytes || signature.size != hybrid.signatureBytes) return false
        val publicParts = decodeEnvelope(hybrid.header, pubkey, SECP_PUB_BYTES, hybrid.pqSpkiBytes) ?: return false
        val signatureParts = decodeEnvelope(hybrid.header, signature, SECP_SIG_BYTES, hybrid.pqSignatureBytes) ?: return false
        if (!isCanonicalLowS(signatureParts.first)) return false
        val domain = domainDigest(hybrid.domain, dataHash)
        val secpOk = try {
            PostchainGtvUtils.cryptoSystem.validatePubKey(publicParts.first) &&
                CURVE.curve.decodePoint(publicParts.first).getEncoded(true).contentEquals(publicParts.first) &&
                PostchainGtvUtils.cryptoSystem.verifyDigest(
                    domain,
                    PostchainSignature(publicParts.first, signatureParts.first),
                )
        } catch (_: Exception) {
            false
        }
        if (!secpOk) return false
        return verifyPqMessage(hybrid.jcaAlgorithm, hybrid.oid, hybrid.pqSpkiBytes, hybrid.pqSignatureBytes,
            domain, publicParts.second, signatureParts.second, hybrid.domain)
    }

    fun verifyMlDsa65(digest: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean =
        verifyMlDsa65Message(digest, pubkey, signature, ByteArray(0))

    /**
     * Pure (non-prehash) FIPS 204 ML-DSA-65 verification of [message] under [context], on the code
     * path the builtin uses. The context is set after `initVerify`, which works on every
     * BouncyCastle release. Returns `false` for anything malformed.
     */
    fun verifyMlDsa65Message(message: ByteArray, pubkey: ByteArray, signature: ByteArray, context: ByteArray): Boolean =
        verifyPqMessage(ALGORITHM, OID, SPKI_BYTES, SIGNATURE_BYTES, message, pubkey, signature, context)

    /**
     * Pure FIPS 204 / FIPS 205 verification of [message] under [context] for exactly one parameter set ([oid], with
     * absent parameters, canonical DER and exact sizes). Returns `false` for anything malformed.
     */
    fun verifyPqMessage(
        jcaAlgorithm: String,
        oid: ASN1ObjectIdentifier,
        spkiBytes: Int,
        signatureBytes: Int,
        message: ByteArray,
        pubkey: ByteArray,
        signature: ByteArray,
        context: ByteArray,
    ): Boolean {
        require(context.size <= MAX_CONTEXT_BYTES) { "FIPS 204/205 context must be at most $MAX_CONTEXT_BYTES bytes" }
        if (pubkey.size != spkiBytes || signature.size != signatureBytes) return false
        val spki = canonicalSpki(pubkey) ?: return false
        if (spki.algorithm.algorithm != oid || spki.algorithm.parameters != null) return false
        ensureProvider()
        return try {
            val publicKey = KeyFactory.getInstance(jcaAlgorithm, PROVIDER)
                .generatePublic(X509EncodedKeySpec(pubkey))
            if (!publicKey.encoded.contentEquals(pubkey)) return false
            Signature.getInstance(jcaAlgorithm, PROVIDER).run {
                initVerify(publicKey)
                if (context.isNotEmpty()) setParameter(ContextParameterSpec(context))
                update(message)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun domainDigest(prefix: ByteArray, dataHash: ByteArray): ByteArray {
        val input = ByteArray(prefix.size + dataHash.size)
        System.arraycopy(prefix, 0, input, 0, prefix.size)
        System.arraycopy(dataHash, 0, input, prefix.size, dataHash.size)
        return MessageDigest.getInstance("SHA-256").digest(input)
    }

    private fun decodeEnvelope(header: ByteArray, bytes: ByteArray, firstLength: Int, secondLength: Int): Pair<ByteArray, ByteArray>? {
        if (bytes.size != 4 + 2 + firstLength + 2 + secondLength) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(header)) return null
        if (readU16(bytes, 4) != firstLength) return null
        val secondAt = 6 + firstLength
        if (readU16(bytes, secondAt) != secondLength) return null
        return bytes.copyOfRange(6, 6 + firstLength) to bytes.copyOfRange(secondAt + 2, bytes.size)
    }

    private fun readU16(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)

    private fun isCanonicalLowS(signature: ByteArray): Boolean {
        if (signature.size != SECP_SIG_BYTES) return false
        val r = BigInteger(1, signature.copyOfRange(0, 32))
        val s = BigInteger(1, signature.copyOfRange(32, 64))
        return r > BigInteger.ZERO && r < CURVE.n && s > BigInteger.ZERO && s <= HALF_CURVE_ORDER
    }

    private fun canonicalSpki(bytes: ByteArray): SubjectPublicKeyInfo? {
        if (bytes.isEmpty() || bytes[0] != 0x30.toByte()) return null
        return try {
            val parsed = ASN1InputStream(ByteArrayInputStream(bytes), bytes.size).use { it.readObject() }
                ?: return null
            if (parsed.encoded.size != bytes.size) return null
            val spki = SubjectPublicKeyInfo.getInstance(parsed)
            val der = spki.getEncoded(ASN1Encoding.DER)
            if (!der.contentEquals(bytes)) null else spki
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureProvider() {
        if (Security.getProvider(PROVIDER) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }
}
