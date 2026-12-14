/*
 * Copyright (C) 2026 ChromaWay AB. See LICENSE for license information.
 */

package net.postchain.rell.base.lib

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import net.postchain.common.hexStringToByteArray
import net.postchain.common.toHex
import net.postchain.rell.base.testutils.BaseRellTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Conformance of `crypto.pqc_verify_signature` with NIST and with the other implementations of
 * the Chromia PQ signature spec v1.
 *
 * - NIST ACVP FIPS 204 sigVer, ML-DSA-65, external interface, pure: 15 cases, every verdict must match.
 * - Spec v1 cross-implementation vectors (Postchain sandbox, Rell sandbox, TypeScript SDK, FT4, Postchain
 *   upstream): each valid vector verifies through the Rell builtin, under its own algorithm only, and fails
 *   when one digest bit flips. The hybrid vector produced before the spec's ML-DSA context must fail.
 */
class LibCryptoPqcConformanceTest : BaseRellTest() {
    private val mapper = ObjectMapper()

    private fun load(name: String): JsonNode {
        val url = javaClass.getResource("/pqc/$name") ?: throw IllegalStateException("Missing test resource /pqc/$name")
        return url.openStream().use { mapper.readTree(it) }
    }

    private fun JsonNode.bytes(field: String) = get(field).asText().hexStringToByteArray()

    @Test fun nistAcvpMlDsa65SigVer() {
        val cases = load("acvp-ml-dsa-65-sigver.json").get("sigVer").toList()
        assertEquals(15, cases.size)
        val prefix = "308207b2300b0609608648016503040312038207a100".hexStringToByteArray()
        var valid = 0
        for (case in cases) {
            val expected = case.get("testPassed").asBoolean()
            val actual = Lib_Crypto_Pqc.verifyMlDsa65Message(
                case.bytes("message"), prefix + case.bytes("pk"), case.bytes("signature"), case.bytes("context"),
            )
            assertEquals(expected, actual, "tcId ${case.get("tcId").asText()} (${case.get("reason")?.asText()})")
            if (expected) valid++
        }
        assertTrue(valid in 1 until cases.size)
    }

    @Test fun specV1VectorsThroughTheBuiltin() {
        val vectors = load("pqc-spec-v1-vectors.json").get("vectors").toList()
        assertEquals(9, vectors.size)
        val algorithms = vectors.map { it.get("algorithm").asText() }.toSet()
        for (v in vectors) {
            val algorithm = v.get("algorithm").asText()
            val digest = v.bytes("digest")
            val expected = v.get("expectValid").asBoolean()
            chk(call(digest, v.bytes("publicKey"), v.bytes("signature"), algorithm), "boolean[$expected]")
            if (!expected) continue
            val flipped = digest.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            chk(call(flipped, v.bytes("publicKey"), v.bytes("signature"), algorithm), "boolean[false]")
            for (other in algorithms - algorithm) {
                chk(call(digest, v.bytes("publicKey"), v.bytes("signature"), other), "boolean[false]")
            }
        }
    }

    private fun call(digest: ByteArray, pubkey: ByteArray, signature: ByteArray, algorithm: String) =
        "crypto.pqc_verify_signature(x'${digest.toHex()}', x'${pubkey.toHex()}', x'${signature.toHex()}', '$algorithm')"
}
