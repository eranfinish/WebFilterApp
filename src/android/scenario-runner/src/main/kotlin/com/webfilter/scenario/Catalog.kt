package com.webfilter.scenario

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

/** One scenario of the catalog with the fixture it runs on. */
class CatalogEntry(val id: String, val title: String, val file: String, val scenario: JsonObject, val fixture: JsonObject)

/** Reads tests/simulation/scenarios and fixtures from the repo and filters by layer and platform. */
object Catalog {
    /** Every scenario whose layers contain `engine` and whose platforms contain [platform], ordered by id. */
    fun load(scenariosDir: File, platform: String = "android"): List<CatalogEntry> {
        val fixturesDir = File(scenariosDir.parentFile, "fixtures")
        val fixtures = HashMap<String, JsonObject>()
        val result = ArrayList<CatalogEntry>()
        for (file in scenariosDir.walkTopDown().filter { it.isFile && it.extension == "json" }.sortedBy { it.path }) {
            val suite = Json.parseToJsonElement(file.readText()).obj()
            val fixtureName = suite.optStr("fixture") ?: "family-base"
            val fixture = fixtures.getOrPut(fixtureName) { Json.parseToJsonElement(File(fixturesDir, "$fixtureName.json").readText()).obj() }
            for (node in suite.child("scenarios").arr()) {
                val layers = (node.child("layers") ?: suite.child("layers")).arr().map { it.toString().trim('"') }
                val platforms = (node.child("platforms") ?: suite.child("platforms")).arr().map { it.toString().trim('"') }
                if ("engine" in layers && platform in platforms) result.add(CatalogEntry(node.str("id"), node.str("title"), file.name, node.obj(), fixture))
            }
        }
        return result.sortedBy { it.id }
    }
}
