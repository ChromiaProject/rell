/*
 * Copyright (C) 2026 ChromaWay AB. See LICENSE for license information.
 */

package net.postchain.rell.base.lib

import net.postchain.common.toHex
import net.postchain.rell.base.testutils.BaseRellTest
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The Rell builtin must accept a signature produced the way Postchain `MlDsa65CryptoSystem` signs,
 * and must reject the SHA-256 tag the FT4 test adapter used.
 */
class LibCryptoPqcMlDsa65Test : BaseRellTest() {
    @Test fun mlDsa65SignatureVerifiesInRell() {
        val (pub, sig) = sign(MLDSAParameterSpec.ml_dsa_65, DIGEST)
        assertEquals(1974, pub.size)
        assertEquals(3309, sig.size)
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub)}, ${hex(sig)}, 'ml-dsa-65')",
            "boolean[true]",
        )
    }

    @Test fun otherParameterSetsAndTheTestHashDoNotVerify() {
        val (pub65, sig65) = sign(MLDSAParameterSpec.ml_dsa_65, DIGEST)
        val (pub44, sig44) = sign(MLDSAParameterSpec.ml_dsa_44, DIGEST)
        assertEquals(NISTObjectIdentifiers.id_ml_dsa_44.id, oid(pub44))
        assertEquals(NISTObjectIdentifiers.id_ml_dsa_65.id, oid(pub65))

        val flipped = sig65.copyOf()
        flipped[0] = (flipped[0].toInt() xor 1).toByte()
        val otherDigest = MessageDigest.getInstance("SHA-256").digest("other".toByteArray())
        val tag = ft4TestTag(DIGEST, pub65)
        assertEquals(3309, tag.size)
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub44)}, ${hex(sig44)}, 'ml-dsa-65')",
            "boolean[false]",
        )
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub44)}, ${hex(sig65)}, 'ml-dsa-65')",
            "boolean[false]",
        )
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub65)}, ${hex(sig44)}, 'ml-dsa-65')",
            "boolean[false]",
        )
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub65)}, ${hex(flipped)}, 'ml-dsa-65')",
            "boolean[false]",
        )
        chk(
            "crypto.pqc_verify_signature(${hex(otherDigest)}, ${hex(pub65)}, ${hex(sig65)}, 'ml-dsa-65')",
            "boolean[false]",
        )
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub65)}, ${hex(tag)}, 'ml-dsa-65')",
            "boolean[false]",
        )
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub44)}, ${hex(sig44)}, 'ml-dsa-65')",
            "boolean[false]",
        )
    }

    @Test fun unknownAlgorithmAndBadDigestAreRejected() {
        val (pub, sig) = sign(MLDSAParameterSpec.ml_dsa_65, DIGEST)
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub)}, ${hex(sig)}, 'ml-dsa-44')",
            "rt_err:fn:crypto.pqc_verify_signature:unknown_algorithm:ml-dsa-44",
        )
        chk(
            "crypto.pqc_verify_signature(${hex(DIGEST)}, ${hex(pub)}, ${hex(sig)}, 'dilithium2')",
            "rt_err:fn:crypto.pqc_verify_signature:unknown_algorithm:dilithium2",
        )
        chk(
            "crypto.pqc_verify_signature(x'11', ${hex(pub)}, ${hex(sig)}, 'ml-dsa-65')",
            "rt_err:fn:crypto.pqc_verify_signature:datahash_size:1",
        )
    }

    private fun oid(pub: ByteArray): String =
        org.bouncycastle.asn1.x509.SubjectPublicKeyInfo.getInstance(
            org.bouncycastle.asn1.ASN1InputStream(pub).readObject(),
        ).algorithm.algorithm.id

    private fun hex(bytes: ByteArray) = "x'${bytes.toHex()}'"

    companion object {
        private val DIGEST: ByteArray = MessageDigest.getInstance("SHA-256").digest("chromia-ml-dsa-65".toByteArray())

        init {
            if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
                Security.addProvider(BouncyCastleProvider())
            }
        }

        private fun sign(spec: MLDSAParameterSpec, digest: ByteArray): Pair<ByteArray, ByteArray> {
            val generator = KeyPairGenerator.getInstance("ML-DSA", BouncyCastleProvider.PROVIDER_NAME)
            generator.initialize(spec, SecureRandom())
            val keys = generator.generateKeyPair()
            val signature = Signature.getInstance("ML-DSA", BouncyCastleProvider.PROVIDER_NAME).run {
                initSign(keys.private)
                update(digest)
                sign()
            }
            return keys.public.encoded to signature
        }

        /** The tag `pqc_test_verifier.rell` accepts. It is not an ML-DSA signature. */
        private fun ft4TestTag(digest: ByteArray, pubkey: ByteArray): ByteArray {
            val secret = MessageDigest.getInstance("SHA-256")
                .digest("test-only-rell-0.16.7-pqc-adapter-key".toByteArray())
            val tag = MessageDigest.getInstance("SHA-256").digest(secret + digest + pubkey)
            return tag + ByteArray(3309 - tag.size) { 0x5a }
        }
    }
}
