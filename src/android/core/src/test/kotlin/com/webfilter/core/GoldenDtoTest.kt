package com.webfilter.core

import com.webfilter.core.dto.BundleMapper
import com.webfilter.core.dto.ChangeEvent
import com.webfilter.core.dto.CreateRequestDto
import com.webfilter.core.dto.CreateRequestResult
import com.webfilter.core.dto.FamilyBundle
import com.webfilter.core.dto.HubJson
import com.webfilter.core.dto.SnapshotDto
import com.webfilter.core.dto.SyncMapper
import com.webfilter.core.dto.UploadDto
import com.webfilter.core.dto.UploadResult
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Golden JSON written by the C# contracts (tests/AndroidCorpus): decoding and encoding with the Kotlin DTOs reproduces the
 * same JSON tree, so the two sides read and write one wire format. Trees are compared, not strings.
 */
class GoldenDtoTest {
    private fun golden(name: String): JsonElement = Json.parseToJsonElement(File(CorpusSupport.goldenDir, name).readText(Charsets.UTF_8))

    private fun <T> roundTrip(name: String, serializer: KSerializer<T>): T {
        val tree = golden(name)
        val dto = HubJson.decodeFromJsonElement(serializer, tree)
        assertEquals(tree, HubJson.encodeToJsonElement(serializer, dto), "$name does not round-trip")
        return dto
    }

    @Test
    fun bundles_round_trip() {
        for (name in listOf("bundle-family-base.json", "bundle-family-android.json", "bundle-rich.json")) roundTrip(name, FamilyBundle.serializer())
    }

    @Test
    fun snapshot_upload_and_small_dtos_round_trip() {
        val snapshot = roundTrip("snapshot.json", SnapshotDto.serializer())
        roundTrip("upload.json", UploadDto.serializer())
        val small = golden("small-dtos.json").jsonObject
        assertEquals(small["createRequest"], HubJson.encodeToJsonElement(CreateRequestDto.serializer(), HubJson.decodeFromJsonElement(CreateRequestDto.serializer(), small["createRequest"]!!)))
        assertEquals(small["createRequestResult"], HubJson.encodeToJsonElement(CreateRequestResult.serializer(), HubJson.decodeFromJsonElement(CreateRequestResult.serializer(), small["createRequestResult"]!!)))
        assertEquals(small["changeEvent"], HubJson.encodeToJsonElement(ChangeEvent.serializer(), HubJson.decodeFromJsonElement(ChangeEvent.serializer(), small["changeEvent"]!!)))
        assertEquals(small["uploadResult"], HubJson.encodeToJsonElement(UploadResult.serializer(), HubJson.decodeFromJsonElement(UploadResult.serializer(), small["uploadResult"]!!)))

        // The snapshot reads into the engine's types.
        val engine = SyncMapper.fromDto(snapshot)
        assertEquals(7, engine.version)
        assertEquals(2, engine.decisions!!.size)
        assertEquals(Instant.parse("2026-11-01T14:20:00Z"), engine.decisions!![0].until)
        assertEquals(2, engine.runtime.getValue("m1").grants.size)
        assertEquals(Instant.parse("2026-11-01T15:00:00Z"), engine.runtime.getValue("m1").pausedUntil)
        assertEquals(3, engine.usage.minutesOn("m1", "d1").size)
    }

    /** The simulation fixtures use `youtubeMode` and `timezone`; the C# writer uses `youTubeMode` and `timeZone`. Both are read. */
    @Test
    fun fixtures_read_with_either_spelling_and_write_the_contract_spelling() {
        for ((fixture, goldenName) in listOf("family-base.json" to "bundle-family-base.json", "family-android.json" to "bundle-family-android.json")) {
            val text = File(System.getProperty("webfilter.fixtures"), fixture).readText(Charsets.UTF_8)
            val bundle = HubJson.decodeFromString(FamilyBundle.serializer(), text).copy(version = 12)
            assertEquals(golden(goldenName), HubJson.encodeToJsonElement(FamilyBundle.serializer(), bundle), "$fixture written differently from the C# contract")
        }
    }

    @Test
    fun a_bundle_maps_to_the_engine_config_and_back() {
        val tree = golden("bundle-rich.json")
        val bundle = HubJson.decodeFromJsonElement(FamilyBundle.serializer(), tree)
        val config = BundleMapper.toConfig(bundle)
        assertEquals("Asia/Jerusalem", config.timeZone.id)
        assertEquals(Instant.parse("2026-11-01T14:15:00Z"), config.rules[0].expiresAt)
        assertTrue(config.devices[0].accounts.single { it.accountId == "android-user-11" }.guest)
        assertFalse(config.baseline.blockAdult)
        assertFalse(config.windowsFeatures.notificationsAndSync)
        val back = HubJson.encodeToJsonElement(FamilyBundle.serializer(), BundleMapper.toBundle(config, bundle.version))
        assertEquals(withoutInstants(tree), withoutInstants(back))
    }

    @Test
    fun a_guest_flag_is_dropped_once_the_account_is_linked_and_never_written_when_false() {
        val bundle = HubJson.decodeFromString(FamilyBundle.serializer(),
            """{"timeZone":"Asia/Jerusalem","devices":[{"id":"d","os":"android","role":"agent","accounts":[{"accountId":"a","name":"x","member":"m","isAdmin":false,"guest":true},{"accountId":"b","name":"y","isAdmin":false}]}]}""")
        val config = BundleMapper.toConfig(bundle)
        assertFalse(config.devices[0].accounts[0].guest)
        val text = HubJson.encodeToString(FamilyBundle.serializer(), BundleMapper.toBundle(config, 1))
        assertFalse(text.contains("guest"), text)
    }

    /** A bundle with fewer sections is valid: lists are empty, flags false, the baseline all on (PROTECTION-SPEC). */
    @Test
    fun an_older_bundle_reads_with_defaults() {
        val bundle = HubJson.decodeFromString(FamilyBundle.serializer(), """{"timeZone":"Asia/Jerusalem","windowsFeatures":{"oneDrive":false}}""")
        val config = BundleMapper.toConfig(bundle)
        assertTrue(config.baseline.blockAdult && config.baseline.jumpGuard && config.baseline.blockAds && config.baseline.safeSearch)
        assertEquals(false, config.windowsFeatures.oneDrive)
        assertTrue(config.windowsFeatures.notificationsAndSync)
        assertTrue(config.members.isEmpty())
    }

    private fun withoutInstants(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.filterKeys { it != "expiresAt" }.mapValues { withoutInstants(it.value) })
        is JsonArray -> JsonArray(e.map { withoutInstants(it) })
        else -> e
    }
}
