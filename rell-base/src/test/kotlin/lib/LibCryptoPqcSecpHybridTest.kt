/*
 * Copyright (C) 2026 ChromaWay AB. See LICENSE for license information.
 */

package net.postchain.rell.base.lib

import net.postchain.common.toHex
import net.postchain.crypto.CURVE
import net.postchain.crypto.Secp256K1CryptoSystem
import net.postchain.crypto.Signature as PostchainSignature
import net.postchain.crypto.encodeSignature
import net.postchain.rell.base.testutils.BaseRellTest
import org.bouncycastle.jcajce.spec.ContextParameterSpec
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.bouncycastle.jcajce.spec.SLHDSAParameterSpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Security
import java.security.Signature
import java.security.spec.AlgorithmParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `crypto.pqc_verify_signature` for the secp256k1 hybrids registered after `hybrid-secp256k1-mldsa65`:
 * SLH-DSA-SHA2-192f (0x03), SLH-DSA-SHA2-192s (0x04), ML-DSA-87 (0x05), SLH-DSA-SHA2-256s (0x06) and SLH-DSA-SHA2-256f (0x07),
 * with real secp256k1 and real FIPS 204 / FIPS 205 signatures from BouncyCastle.
 */
class LibCryptoPqcSecpHybridTest : BaseRellTest() {
    private val secp = Secp256K1CryptoSystem()
    private val digest = sha256("validator-backup-block".toByteArray())

    private class Case(val id: String, val idByte: Int, val jca: String, val spec: AlgorithmParameterSpec,
                       val wrongSpec: AlgorithmParameterSpec, val pubkeyBytes: Int, val signatureBytes: Int)

    private val cases = listOf(
        Case("hybrid-secp256k1-slhdsa-sha2-192f", 0x03, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_192f,
            SLHDSAParameterSpec.slh_dsa_shake_192f, 107, 35736),
        Case("hybrid-secp256k1-slhdsa-sha2-192s", 0x04, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_192s,
            SLHDSAParameterSpec.slh_dsa_shake_192s, 107, 16296),
        Case("hybrid-secp256k1-mldsa87", 0x05, "ML-DSA", MLDSAParameterSpec.ml_dsa_87,
            MLDSAParameterSpec.ml_dsa_65, 2655, 4699),
        Case("hybrid-secp256k1-slhdsa-sha2-256s", 0x06, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_256s,
            SLHDSAParameterSpec.slh_dsa_shake_256s, 123, 29864),
        Case("hybrid-secp256k1-slhdsa-sha2-256f", 0x07, "SLH-DSA", SLHDSAParameterSpec.slh_dsa_sha2_256f,
            SLHDSAParameterSpec.slh_dsa_shake_256f, 123, 49928),
    )
    private val allIds = cases.map { it.id } + "hybrid-secp256k1-mldsa65"

    @Test fun eachHybridVerifiesThroughTheBuiltinAndFailsClosed() {
        for (c in cases) {
            val signed = sign(c, digest)
            assertEquals(c.pubkeyBytes, signed.pubkey.size, c.id)
            assertEquals(c.signatureBytes, signed.signature.size, c.id)
            assertEquals(c.pubkeyBytes, Lib_Crypto_Pqc.SECP_HYBRIDS.getValue(c.id).pubkeyBytes)
            assertEquals(c.signatureBytes, Lib_Crypto_Pqc.SECP_HYBRIDS.getValue(c.id).signatureBytes)
            chk(call(digest, signed.pubkey, signed.signature, c.id), "boolean[true]")

            // another digest, and one flipped bit in either half or the key
            chk(call(sha256(digest), signed.pubkey, signed.signature, c.id), "boolean[false]")
            for (i in listOf(10, signed.signature.size / 2, signed.signature.size - 1)) {
                chk(call(digest, signed.pubkey, flip(signed.signature, i), c.id), "boolean[false]")
            }
            chk(call(digest, flip(signed.pubkey, signed.pubkey.size - 1), signed.signature, c.id), "boolean[false]")
            chk(call(digest, flip(signed.pubkey, 10), signed.signature, c.id), "boolean[false]")

            // the same bytes under every other algorithm id, and with the id byte relabelled
            for (other in allIds - c.id) {
                chk(call(digest, signed.pubkey, signed.signature, other), "boolean[false]")
            }
            for (b in listOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0xFF).filter { it != c.idByte }) {
                val key = signed.pubkey.copyOf().also { it[3] = b.toByte() }
                val sig = signed.signature.copyOf().also { it[3] = b.toByte() }
                for (id in allIds) chk(call(digest, key, sig, id), "boolean[false]")
            }

            // high-S secp256k1 half that the classical verifier accepts
            val r = BigInteger(1, signed.secpSig.copyOfRange(0, 32))
            val s = BigInteger(1, signed.secpSig.copyOfRange(32, 64))
            val high = encodeSignature(r, CURVE.n.subtract(s))
            assertTrue(secp.verifyDigest(signed.domain, PostchainSignature(signed.secpPub, high)))
            chk(call(digest, signed.pubkey, encode(c, high, signed.pqSig), c.id), "boolean[false]")
        }
    }

    @Test fun postQuantumHalfMustBindTheDomainContextAndTheParameterSet() {
        for (c in cases) {
            // empty context (pure signature over d') is rejected; so is a raw-digest signature
            val noContext = sign(c, digest, pqContext = ByteArray(0))
            chk(call(digest, noContext.pubkey, noContext.signature, c.id), "boolean[false]")
            val rawDigest = sign(c, digest, signedMessage = digest)
            chk(call(digest, rawDigest.pubkey, rawDigest.signature, c.id), "boolean[false]")
            // a key of another parameter set, even one with the same SPKI size, is rejected
            val wrong = sign(c, digest, spec = c.wrongSpec)
            chk(call(digest, wrong.pubkey, wrong.signature, c.id), "boolean[false]")
        }
    }

    @Test fun unknownAlgorithmIsAnError() {
        chk("crypto.pqc_verify_signature(x'${digest.toHex()}', x'00', x'00', 'hybrid-secp256k1-slhdsa-sha2-128s')",
            "rt_err:fn:crypto.pqc_verify_signature:unknown_algorithm:hybrid-secp256k1-slhdsa-sha2-128s")
    }

    private class Signed(val pubkey: ByteArray, val signature: ByteArray, val domain: ByteArray,
                         val secpPub: ByteArray, val secpSig: ByteArray, val pqSig: ByteArray)

    private fun sign(
        c: Case,
        accountDigest: ByteArray,
        pqContext: ByteArray = domainBytes(c),
        signedMessage: ByteArray = domainDigest(c, accountDigest),
        spec: AlgorithmParameterSpec = c.spec,
    ): Signed {
        val secpKey = secp.generateKeyPair()
        val pq = KeyPairGenerator.getInstance(c.jca, "BC").apply { initialize(spec) }.generateKeyPair()
        val secpSig = secp.buildSigMaker(secpKey).signDigest(signedMessage).data
        val pqSig = Signature.getInstance(c.jca, "BC").run {
            initSign(pq.private)
            if (pqContext.isNotEmpty()) setParameter(ContextParameterSpec(pqContext))
            update(signedMessage)
            sign()
        }
        return Signed(
            pubkey = encode(c, secpKey.pubKey.data, pq.public.encoded),
            signature = encode(c, secpSig, pqSig),
            domain = domainDigest(c, accountDigest),
            secpPub = secpKey.pubKey.data,
            secpSig = secpSig,
            pqSig = pqSig,
        )
    }

    private fun domainBytes(c: Case) = "chromia-pqc-v1:${c.id}".toByteArray(Charsets.US_ASCII)
    private fun domainDigest(c: Case, digest: ByteArray) = sha256(domainBytes(c) + digest)

    private fun encode(c: Case, first: ByteArray, second: ByteArray): ByteArray {
        val out = ByteArray(4 + 2 + first.size + 2 + second.size)
        byteArrayOf(0x50, 0x51, 0x01, c.idByte.toByte()).copyInto(out)
        out[4] = ((first.size ushr 8) and 0xFF).toByte()
        out[5] = (first.size and 0xFF).toByte()
        first.copyInto(out, 6)
        val at = 6 + first.size
        out[at] = ((second.size ushr 8) and 0xFF).toByte()
        out[at + 1] = (second.size and 0xFF).toByte()
        second.copyInto(out, at + 2)
        return out
    }

    private fun flip(bytes: ByteArray, index: Int) = bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun call(digest: ByteArray, pubkey: ByteArray, signature: ByteArray, algorithm: String) =
        "crypto.pqc_verify_signature(x'${digest.toHex()}', x'${pubkey.toHex()}', x'${signature.toHex()}', '$algorithm')"

    companion object {
        init {
            if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
                Security.addProvider(BouncyCastleProvider())
            }
        }
    }
}
