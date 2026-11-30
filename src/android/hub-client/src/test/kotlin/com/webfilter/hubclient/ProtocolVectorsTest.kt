package com.webfilter.hubclient

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.cert.CertificateException
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The pairing proofs against vectors made by the real C# code (HubPairing.Mac / AgentProofData, HubCertificates):
 * src/test/resources/vectors/GenerateProofVectors.cs produced proof-vectors.json (see its header for the command).
 */
class ProtocolVectorsTest {
    private val vectors: JsonObject = Json.parseToJsonElement(
        javaClass.getResourceAsStream("/vectors/proof-vectors.json")!!.readBytes().toString(Charsets.UTF_8),
    ).jsonObject

    private fun bytes(name: String): ByteArray = Base64.getDecoder().decode(vectors.getValue(name).jsonPrimitive.content)
    private val code get() = vectors.getValue("code").jsonPrimitive.content

    @Test
    fun theCodeInTheVectorNeedsNormalizing() {
        assertEquals("abcd-efgh-jkmn", code)
        assertEquals("ABCDEFGHJKMN", PairingCode.normalize(code))
    }

    @Test
    fun agentProofMatchesTheCSharpAlgorithmOverCsrAndTheServerLeaf() {
        assertContentEquals(bytes("agentProofBase64"), PairingProof.agent(code, bytes("csrDerBase64"), bytes("serverLeafDerBase64")))
    }

    @Test
    fun aProofOverTheCaInsteadOfTheLeafDoesNotMatch() {
        // The wrong comment in HubApi.cs describes this one; HubLink.cs and the hub use the leaf.
        assertContentEquals(bytes("agentProofOverCaBase64"), PairingProof.agent(code, bytes("csrDerBase64"), bytes("caDerBase64")))
        assertFalse(bytes("agentProofOverCaBase64").contentEquals(PairingProof.agent(code, bytes("csrDerBase64"), bytes("serverLeafDerBase64"))))
    }

    @Test
    fun hubProofMatchesTheCSharpAlgorithmAndOrderMatters() {
        assertContentEquals(bytes("hubProofBase64"), PairingProof.hub(code, bytes("clientCertDerBase64"), bytes("caDerBase64")))
        assertContentEquals(bytes("hubProofWrongOrderBase64"), PairingProof.hub(code, bytes("caDerBase64"), bytes("clientCertDerBase64")))
        assertFalse(bytes("hubProofBase64").contentEquals(bytes("hubProofWrongOrderBase64")))
    }

    @Test
    fun theCodeIsNormalizedLikeTheHub() {
        val same = PairingProof.agent("ABCD EFGH jkmn", bytes("csrDerBase64"), bytes("serverLeafDerBase64"))
        assertContentEquals(bytes("agentProofBase64"), same)
        assertEquals(null, PairingCode.parse("ABCD-EFGH-JKM"))
        assertEquals(null, PairingCode.parse("ABCD-EFGH-JKMNP"))
        assertEquals("ABCDEFGHJKMN", PairingCode.parse("abcd-efgh-jkmn"))
    }

    @Test
    fun theVectorsPkiPassesTheServerLeafChecksAndTheHubsDeviceCertificateDoesNot() {
        val ca = CertChecks.parse(bytes("caDerBase64"))
        val now = Instant.now()
        CertChecks.requireCa(ca, now)
        CertChecks.requireServerLeaf(CertChecks.parse(bytes("serverLeafDerBase64")), ca, now)
        // The C# hub's own ChainsTo accepts a device certificate as the hub (A0-8 finding 2); this client must not.
        assertEquals("True", vectors.getValue("csharpChainsToAcceptsDeviceCertAsHub").jsonPrimitive.content)
        val failure = assertFailsWith<CertificateException> { CertChecks.requireServerLeaf(CertChecks.parse(bytes("clientCertDerBase64")), ca, now) }
        assertTrue("server authentication" in failure.message!!)
    }
}
