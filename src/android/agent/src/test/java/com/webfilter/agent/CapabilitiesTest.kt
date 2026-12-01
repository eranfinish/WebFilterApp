package com.webfilter.agent

import com.webfilter.agent.sync.AgentSyncDelegate
import com.webfilter.agent.sync.AndroidCapabilities
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CapabilitiesTest {
    private fun hubNames(): List<String> {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "src/WebFilter.Contracts/Hub/DeviceCapabilities.cs") }.firstOrNull { it.isFile }
            ?: File("../../WebFilter.Contracts/Hub/DeviceCapabilities.cs").also { check(it.isFile) { "cannot find DeviceCapabilities.cs from ${File("").absolutePath}" } }
        return Regex("""public const string \w+ = "(\w+)";""").findAll(file.readText()).map { it.groupValues[1] }.toList()
    }

    @Test fun theHubVocabularyHasFifteenNames() = assertEquals(15, hubNames().size)

    @Test fun everyNameWeReportIsInTheHubsClosedList() {
        val known = hubNames().toSet()
        for (c in AndroidCapabilities.REPORTED) assertTrue(c in known, "$c is not a hub capability")
        assertEquals(AndroidCapabilities.REPORTED.toSet().size, AndroidCapabilities.REPORTED.size, "no duplicates")
    }

    @Test fun whatIsNotEnforcedIsNotReported() {
        for (c in listOf("urlRegex", "youtubeChannels", "youtubeChannelSearch", "appAllowlist", "appNetwork", "screenTime", "browsingTime", "jumpGuard", "ads", "searchLog"))
            assertTrue(c !in AndroidCapabilities.REPORTED, c)
    }

    @Test fun theSyncDelegateOffersThemWithEveryUpload() {
        val d = AgentSyncDelegate(
            snapshots = com.webfilter.agent.link.SnapshotStore(File.createTempFile("snap", ".json")),
            meta = com.webfilter.agent.link.LinkMetaStore(File.createTempFile("meta", ".json")),
            core = com.webfilter.core.engine.AgentCore("tablet"),
            onSnapshotApplied = {},
        )
        assertEquals(AndroidCapabilities.REPORTED, d.capabilities())
    }
}
