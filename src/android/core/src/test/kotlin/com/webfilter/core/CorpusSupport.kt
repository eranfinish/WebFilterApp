package com.webfilter.core

import com.webfilter.core.engine.Decider
import com.webfilter.core.testing.Icu4jIdnMapper
import com.webfilter.core.urls.UrlNormalizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.assertTrue

/** Loads the files written by tests/AndroidCorpus and collects mismatches with readable lines. */
object CorpusSupport {
    private val corpusDir = File(System.getProperty("webfilter.corpus") ?: error("webfilter.corpus is not set"))
    val goldenDir = File(System.getProperty("webfilter.golden") ?: error("webfilter.golden is not set"))

    fun load(name: String): JsonObject = Json.parseToJsonElement(File(corpusDir, name).readText(Charsets.UTF_8)).jsonObject

    fun cases(name: String): List<JsonObject> = load(name)["cases"]!!.jsonArray.map { it.jsonObject }

    /** The engine under test, with ICU4J as the IDN mapper. */
    fun decider() = Decider(UrlNormalizer(Icu4jIdnMapper()))

    fun urls() = UrlNormalizer(Icu4jIdnMapper())

    fun assertNoMismatches(what: String, total: Int, mismatches: List<String>) {
        assertTrue(total > 0, "$what: the corpus is empty")
        assertTrue(mismatches.isEmpty(), "$what: ${mismatches.size} of $total differ from the C# oracle. First ${minOf(40, mismatches.size)}:\n  " + mismatches.take(40).joinToString("\n  "))
    }
}

internal fun JsonElement?.s(key: String): String? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
internal fun JsonElement?.i(key: String): Int? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull
internal fun JsonElement?.b(key: String): Boolean? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull
internal fun JsonElement?.o(key: String): JsonObject? = (this as? JsonObject)?.get(key) as? JsonObject
internal fun JsonElement?.a(key: String): JsonArray? = (this as? JsonObject)?.get(key) as? JsonArray
internal fun JsonElement.prim(): JsonPrimitive = jsonPrimitive
