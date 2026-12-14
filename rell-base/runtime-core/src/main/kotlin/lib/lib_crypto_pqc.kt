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
 * Rell binding for the Postchain ML-DSA-65 verifier.
 *
 * Follows the Chromia PQ signature spec v1, like Postchain, FT4 and the TypeScript SDK.
 * - `ml-dsa-65` matches Postchain `MlDsa65CryptoSystem`: pure ML-DSA over the 32-byte digest,
 *   empty FIPS 204 context.
 * - `hybrid-secp256k1-mldsa65` matches the FT4 envelope. With D = "chromia-pqc-v1:hybrid-secp256k1-mldsa65"
 *   and d' = SHA-256(D || digest), secp256k1 must verify d' and ML-DSA-65 must verify d' with the
 *   FIPS 204 context set to D. A digest tag is not a signature.
 *
 * This does not replace secp256k1 consensus. The object is public so that conformance tests
 * (NIST ACVP, cross-implementation vectors) can reach [verifyMlDsa65Message].
 */
object Lib_Crypto_Pqc {
    private const val PROVIDER = "BC"
    private const val ALGORITHM = "ML-DSA"
    private const val SCHEME_ID = "ml-dsa-65"
    private const val HYBRID_ID = "hybrid-secp256k1-mldsa65"
    private const val HYBRID_DOMAIN = "chromia-pqc-v1:hybrid-secp256k1-mldsa65"
    private val HYBRID_DOMAIN_BYTES = HYBRID_DOMAIN.toByteArray(Charsets.US_ASCII)
    private const val MAX_CONTEXT_BYTES = 255
    private val HYBRID_HEADER = byteArrayOf(0x50, 0x51, 0x01, 0x02)
    private const val DIGEST_BYTES = 32
    private const val SECP_PUB_BYTES = 33
    private const val SECP_SIG_BYTES = 64
    private const val HYBRID_PUB_BYTES = 2015
    private const val HYBRID_SIG_BYTES = 3381

    /** FIPS 204 Table 2, same sizes measured against BouncyCastle 1.87. */
    private const val SPKI_BYTES = 1974
    private const val SIGNATURE_BYTES = 3309

    private val OID = NISTObjectIdentifiers.id_ml_dsa_65

    fun register(dsl: Ld_NamespaceDsl) = with(dsl) {
        function("pqc_verify_signature", result = "boolean", pure = true, since = "0.17.0") {
            """
                Verify an ML-DSA-65 signature, or a hybrid secp256k1 + ML-DSA-65 signature, over a 32-byte digest.

                `ml-dsa-65` requires the canonical 1,974-byte SPKI and a 3,309-byte signature.
                `hybrid-secp256k1-mldsa65` requires the 2,015-byte FT4 envelope and a 3,381-byte envelope.
                Both hybrid halves must verify the domain digest; the ML-DSA half uses the domain string as its
                FIPS 204 context. A SHA-256 tag is rejected.
                secp256k1-only signatures still use `verify_signature()`.
            """.comment()
            val data_hash by param(Rt_ByteArrayValue, comment = "the 32-byte digest that was signed")
            val pubkey by param(Rt_ByteArrayValue, comment = "the ML-DSA-65 public key, or the hybrid envelope")
            val signature by param(Rt_ByteArrayValue, comment = "the ML-DSA-65 signature, or the hybrid envelope")
            val algorithm by param(Rt_TextValue, comment = "ml-dsa-65 or hybrid-secp256k1-mldsa65")
            body(Rt_BooleanValue) {
                Rt_Utils.check(data_hash.value.size == DIGEST_BYTES) {
                    "fn:crypto.pqc_verify_signature:datahash_size:${data_hash.value.size}" to
                        "Wrong size of data hash: ${data_hash.value.size} instead of $DIGEST_BYTES"
                }
                when (algorithm.value) {
                    SCHEME_ID -> verifyMlDsa65(data_hash.value, pubkey.value, signature.value)
                    HYBRID_ID -> verifyHybrid(data_hash.value, pubkey.value, signature.value)
                    else -> throw Rt_Exception.common(
                        "fn:crypto.pqc_verify_signature:unknown_algorithm:${algorithm.value}",
                        "Unsupported PQC algorithm: ${algorithm.value}",
                    )
                }
            }
        }
    }

    fun verifyHybrid(dataHash: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean {
        if (pubkey.size != HYBRID_PUB_BYTES || signature.size != HYBRID_SIG_BYTES) return false
        val publicParts = decodeEnvelope(pubkey, SECP_PUB_BYTES, SPKI_BYTES) ?: return false
        val signatureParts = decodeEnvelope(signature, SECP_SIG_BYTES, SIGNATURE_BYTES) ?: return false
        if (!isCanonicalLowS(signatureParts.first)) return false
        val domain = domainDigest(dataHash)
        val secpOk = try {
            PostchainGtvUtils.cryptoSystem.validatePubKey(publicParts.first) &&
                PostchainGtvUtils.cryptoSystem.verifyDigest(
                    domain,
                    PostchainSignature(publicParts.first, signatureParts.first),
                )
        } catch (_: Exception) {
            false
        }
        if (!secpOk) return false
        return verifyMlDsa65Message(domain, publicParts.second, signatureParts.second, HYBRID_DOMAIN_BYTES)
    }

    fun verifyMlDsa65(digest: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean =
        verifyMlDsa65Message(digest, pubkey, signature, ByteArray(0))

    /**
     * Pure (non-prehash) FIPS 204 ML-DSA-65 verification of [message] under [context], on the code
     * path the builtin uses. The context is set after `initVerify`, which works on every
     * BouncyCastle release. Returns `false` for anything malformed.
     */
    fun verifyMlDsa65Message(message: ByteArray, pubkey: ByteArray, signature: ByteArray, context: ByteArray): Boolean {
        require(context.size <= MAX_CONTEXT_BYTES) { "ML-DSA context must be at most $MAX_CONTEXT_BYTES bytes" }
        if (pubkey.size != SPKI_BYTES || signature.size != SIGNATURE_BYTES) return false
        val spki = canonicalSpki(pubkey) ?: return false
        if (spki.algorithm.algorithm != OID) return false
        ensureProvider()
        return try {
            val publicKey = KeyFactory.getInstance(ALGORITHM, PROVIDER)
                .generatePublic(X509EncodedKeySpec(pubkey))
            Signature.getInstance(ALGORITHM, PROVIDER).run {
                initVerify(publicKey)
                if (context.isNotEmpty()) setParameter(ContextParameterSpec(context))
                update(message)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun domainDigest(dataHash: ByteArray): ByteArray {
        val prefix = HYBRID_DOMAIN_BYTES
        val input = ByteArray(prefix.size + dataHash.size)
        System.arraycopy(prefix, 0, input, 0, prefix.size)
        System.arraycopy(dataHash, 0, input, prefix.size, dataHash.size)
        return MessageDigest.getInstance("SHA-256").digest(input)
    }

    private fun decodeEnvelope(bytes: ByteArray, firstLength: Int, secondLength: Int): Pair<ByteArray, ByteArray>? {
        if (bytes.size != 4 + 2 + firstLength + 2 + secondLength) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(HYBRID_HEADER)) return null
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
