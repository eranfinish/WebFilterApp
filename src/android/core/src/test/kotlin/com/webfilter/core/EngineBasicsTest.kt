package com.webfilter.core

import com.webfilter.core.urls.IdnMapper
import com.webfilter.core.urls.UrlNormalizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EngineBasicsTest {
    /** With no IDN mapper a non-ASCII host cannot be normalized, so the engine blocks it (fail closed) instead of guessing. */
    @Test
    fun without_an_idn_mapper_a_non_ascii_host_is_unparseable() {
        val failClosed = UrlNormalizer()
        assertNull(failClosed.tryNormalize("https://bücher.example/"))
        assertEquals(true, failClosed.isWebUrl("https://bücher.example/"))
        assertNotNull(failClosed.tryNormalize("https://XN--BCHER-KVA.example/"), "ASCII hosts never go through the mapper")
    }

    @Test
    fun a_mapper_is_used_only_for_non_ascii_hosts() {
        var calls = 0
        val urls = UrlNormalizer(IdnMapper { calls++; "xn--bcher-kva.example" })
        assertEquals("xn--bcher-kva.example", urls.tryNormalize("https://bücher.example/")?.host)
        urls.tryNormalize("https://example.com/")
        assertEquals(1, calls)
    }
}
