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
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Security
import java.security.Signature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The FT4 call is `crypto.pqc_verify_signature(digest, pubkey, signature, algorithm)`.
 * This checks that call for the phase-1 hybrid envelope, using a real secp256k1 signature
 * and a real ML-DSA-65 signature. The SHA-256 test tag does not pass.
 */
class LibCryptoPqcHybridTest : BaseRellTest() {
    private val secp = Secp256K1CryptoSystem()

    @Test fun hybridSignatureVerifiesThroughTheFt4Call() {
        val digest = sha256("ft4-auth-digest".toByteArray())
        val signed = signHybrid(digest)
        assertEquals(2015, signed.pubkey.size)
        assertEquals(3381, signed.signature.size)
        chk(call(digest, signed.pubkey, signed.signature), "boolean[true]")

        val flipped = signed.signature.copyOf()
        flipped[flipped.size - 1] = (flipped[flipped.size - 1].toInt() xor 1).toByte()
        chk(call(digest, signed.pubkey, flipped), "boolean[false]")

        val tag = ft4Tag(signed.domain, signed.mlPub)
        val tagged = encode(HEADER, signed.secpSig, tag)
        chk(call(digest, signed.pubkey, tagged), "boolean[false]")

        val raw = signHybridOver(digest, digest)
        assertFalse(raw.domain.contentEquals(digest))
        chk(call(digest, raw.pubkey, raw.signature), "boolean[false]")

        val secpPub = signed.pubkey.copyOfRange(6, 39)
        val high = highS(signed.secpSig)
        assertTrue(secp.verifyDigest(signed.domain, PostchainSignature(secpPub, high)))
        val mlSig = signed.signature.copyOfRange(signed.signature.size - 3309, signed.signature.size)
        chk(call(digest, signed.pubkey, encode(HEADER, high, mlSig)), "boolean[false]")
    }

    @Test fun mlDsaHalfWithEmptyContextIsRejected() {
        val digest = sha256("ft4-auth-digest".toByteArray())
        val preSpec = signHybridOver(digest, domainDigest(digest), mlContext = ByteArray(0))
        chk(call(digest, preSpec.pubkey, preSpec.signature), "boolean[false]")
        val spec = signHybridOver(digest, domainDigest(digest))
        chk(call(digest, spec.pubkey, spec.signature), "boolean[true]")
    }

    @Test fun hybridMlDsaHalfIsNotAPureMlDsa65Signature() {
        val digest = sha256("ft4-auth-digest".toByteArray())
        val signed = signHybrid(digest)
        val mlSig = signed.signature.copyOfRange(signed.signature.size - 3309, signed.signature.size)
        assertTrue(Lib_Crypto_Pqc.verifyMlDsa65Message(signed.domain, signed.mlPub, mlSig, DOMAIN))
        assertFalse(Lib_Crypto_Pqc.verifyMlDsa65(signed.domain, signed.mlPub, mlSig))
        chk("crypto.pqc_verify_signature(${hex(signed.domain)}, ${hex(signed.mlPub)}, ${hex(mlSig)}, 'ml-dsa-65')", "boolean[false]")
    }

    private fun highS(signature: ByteArray): ByteArray {
        val r = BigInteger(1, signature.copyOfRange(0, 32))
        val s = BigInteger(1, signature.copyOfRange(32, 64))
        return encodeSignature(r, CURVE.n.subtract(s))
    }

    private fun call(digest: ByteArray, pubkey: ByteArray, signature: ByteArray) =
        "crypto.pqc_verify_signature(${hex(digest)}, ${hex(pubkey)}, ${hex(signature)}, 'hybrid-secp256k1-mldsa65')"

    private fun signHybrid(digest: ByteArray): Signed = signHybridOver(digest, domainDigest(digest))

    private fun signHybridOver(accountDigest: ByteArray, signedDigest: ByteArray, mlContext: ByteArray = DOMAIN): Signed {
        val secpKey = secp.generateKeyPair()
        val generator = KeyPairGenerator.getInstance("ML-DSA", "BC")
        generator.initialize(MLDSAParameterSpec.ml_dsa_65)
        val ml = generator.generateKeyPair()
        val secpSig = secp.buildSigMaker(secpKey).signDigest(signedDigest).data
        val mlSig = Signature.getInstance("ML-DSA", "BC").run {
            initSign(ml.private)
            if (mlContext.isNotEmpty()) setParameter(ContextParameterSpec(mlContext))
            update(signedDigest)
            sign()
        }
        return Signed(
            pubkey = encode(HEADER, secpKey.pubKey.data, ml.public.encoded),
            signature = encode(HEADER, secpSig, mlSig),
            domain = domainDigest(accountDigest),
            secpSig = secpSig,
            mlPub = ml.public.encoded,
        )
    }

    private fun domainDigest(digest: ByteArray): ByteArray {
        return sha256(DOMAIN + digest)
    }

    private fun encode(header: ByteArray, first: ByteArray, second: ByteArray): ByteArray {
        val out = ByteArray(4 + 2 + first.size + 2 + second.size)
        header.copyInto(out)
        out[4] = ((first.size ushr 8) and 0xFF).toByte()
        out[5] = (first.size and 0xFF).toByte()
        first.copyInto(out, 6)
        val at = 6 + first.size
        out[at] = ((second.size ushr 8) and 0xFF).toByte()
        out[at + 1] = (second.size and 0xFF).toByte()
        second.copyInto(out, at + 2)
        return out
    }

    private fun ft4Tag(domain: ByteArray, mlPub: ByteArray): ByteArray {
        val secret = sha256("test-only-rell-0.16.7-pqc-adapter-key".toByteArray())
        val tag = sha256(secret + domain + mlPub)
        return tag + ByteArray(3309 - tag.size) { 0x5a }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray) = "x'${bytes.toHex()}'"

    private class Signed(
        val pubkey: ByteArray,
        val signature: ByteArray,
        val domain: ByteArray,
        val secpSig: ByteArray,
        val mlPub: ByteArray,
    )

    companion object {
        private val HEADER = byteArrayOf(0x50, 0x51, 0x01, 0x02)
        private val DOMAIN = "chromia-pqc-v1:hybrid-secp256k1-mldsa65".toByteArray(Charsets.US_ASCII)

        init {
            if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
                Security.addProvider(BouncyCastleProvider())
            }
        }
    }
}
