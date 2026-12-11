/*
 * Copyright (C) 2026 ChromaWay AB. See LICENSE for license information.
 */

package net.postchain.rell.base.lib

import net.postchain.rell.base.lmodel.dsl.Ld_NamespaceDsl
import net.postchain.rell.base.runtime.Rt_BooleanValue
import net.postchain.rell.base.runtime.Rt_ByteArrayValue
import net.postchain.rell.base.runtime.Rt_Exception
import net.postchain.rell.base.runtime.Rt_TextValue
import net.postchain.rell.base.runtime.utils.Rt_Utils
import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.Security
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Rell binding for the Postchain ML-DSA-65 verifier.
 *
 * Verification matches [net.postchain] `MlDsa65CryptoSystem`: pure ML-DSA over the 32-byte
 * digest, BouncyCastle `ML-DSA`, no context parameter, and only OID id-ml-dsa-65.
 * A digest tag is not accepted as a signature.
 */
internal object Lib_Crypto_Pqc {
    private const val PROVIDER = "BC"
    private const val ALGORITHM = "ML-DSA"
    private const val SCHEME_ID = "ml-dsa-65"
    private const val DIGEST_BYTES = 32

    /** FIPS 204 Table 2, same sizes measured against BouncyCastle 1.87. */
    private const val SPKI_BYTES = 1974
    private const val SIGNATURE_BYTES = 3309

    private val OID = NISTObjectIdentifiers.id_ml_dsa_65

    fun register(dsl: Ld_NamespaceDsl) = with(dsl) {
        function("pqc_verify_signature", result = "boolean", pure = true, since = "0.17.0") {
            """
                Verify an ML-DSA-65 signature over a 32-byte digest.

                `algorithm` must be `ml-dsa-65`. The public key must be the canonical 1,974-byte
                X.509 SPKI for OID 2.16.840.1.101.3.4.3.18, and the signature must be 3,309 bytes.
                The digest bytes are verified as the message, which is how Postchain `ml-dsa-65` signs.
                Returns `false` when the key, the OID, or the signature does not match.
                This does not verify secp256k1. Use `verify_signature()` for that.
            """.comment()
            val data_hash by param(Rt_ByteArrayValue, comment = "the 32-byte digest that was signed")
            val pubkey by param(Rt_ByteArrayValue, comment = "the ML-DSA-65 public key, X.509 SPKI")
            val signature by param(Rt_ByteArrayValue, comment = "the 3,309-byte ML-DSA-65 signature")
            val algorithm by param(Rt_TextValue, comment = "must be ml-dsa-65")
            body(Rt_BooleanValue) {
                Rt_Utils.check(data_hash.value.size == DIGEST_BYTES) {
                    "fn:crypto.pqc_verify_signature:datahash_size:${data_hash.value.size}" to
                        "Wrong size of data hash: ${data_hash.value.size} instead of $DIGEST_BYTES"
                }
                if (algorithm.value != SCHEME_ID) {
                    throw Rt_Exception.common(
                        "fn:crypto.pqc_verify_signature:unknown_algorithm:${algorithm.value}",
                        "Unsupported PQC algorithm: ${algorithm.value}",
                    )
                }
                verifyMlDsa65(data_hash.value, pubkey.value, signature.value)
            }
        }
    }

    fun verifyMlDsa65(digest: ByteArray, pubkey: ByteArray, signature: ByteArray): Boolean {
        if (pubkey.size != SPKI_BYTES || signature.size != SIGNATURE_BYTES) return false
        val spki = canonicalSpki(pubkey) ?: return false
        if (spki.algorithm.algorithm != OID) return false
        ensureProvider()
        return try {
            val publicKey = KeyFactory.getInstance(ALGORITHM, PROVIDER)
                .generatePublic(X509EncodedKeySpec(pubkey))
            Signature.getInstance(ALGORITHM, PROVIDER).run {
                initVerify(publicKey)
                update(digest)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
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
