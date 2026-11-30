package com.webfilter.scenario

import com.webfilter.core.engine.Decider
import com.webfilter.core.testing.Icu4jIdnMapper
import com.webfilter.core.urls.UrlNormalizer
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs every scenario marked `platforms: android` (layer engine) against :core, one test per scenario id. */
class AndroidScenarioTest {
    private val dir = File(System.getProperty("webfilter.scenarios") ?: error("webfilter.scenarios is not set"))
    private val catalog = Catalog.load(dir, "android")

    @Test
    fun the_catalog_has_the_android_scenarios() {
        // 63 shared with Windows at the time of writing, plus the AND-* scenarios; a drop means a scenario lost its marker.
        assertTrue(catalog.size >= 71, "expected at least 71 android scenarios, found ${catalog.size}")
        assertEquals(catalog.size, catalog.map { it.id }.toSet().size, "scenario ids must be unique")
    }

    @TestFactory
    fun scenarios(): List<DynamicTest> = catalog.map { entry ->
        DynamicTest.dynamicTest(entry.id) {
            val decider = Decider(UrlNormalizer(Icu4jIdnMapper()))
            val failures = ScenarioRunner(entry.fixture, entry.scenario, decider).run()
            assertTrue(failures.isEmpty(), "${entry.id} - ${entry.title} (${entry.file})\n  " + failures.joinToString("\n  "))
        }
    }
}
