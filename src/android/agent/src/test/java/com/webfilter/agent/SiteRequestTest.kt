package com.webfilter.agent

import com.webfilter.agent.share.DraftResult
import com.webfilter.agent.share.ShareOutcome
import com.webfilter.agent.share.SharedUrl
import com.webfilter.agent.share.SiteRequestFactory
import com.webfilter.agent.share.ShareTexts
import com.webfilter.hubclient.RequestOutcome
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class SharedUrlTest {
    @Test fun chromeSharesTitleAndAddressOnSeparateLines() {
        assertEquals("https://example.com/a?b=1", SharedUrl.extract("Some page title\nhttps://example.com/a?b=1"))
    }

    @Test fun anAddressAloneAndAnAddressInASentence() {
        assertEquals("http://site.org/", SharedUrl.extract("http://site.org/"))
        assertEquals("https://site.org/x", SharedUrl.extract("look at this: https://site.org/x, it is great"))
    }

    @Test fun theFirstAddressWins() {
        assertEquals("https://a.com/", SharedUrl.extract("https://a.com/ and https://b.com/"))
    }

    @Test fun trailingPunctuationIsNotPartOfTheAddress() {
        assertEquals("https://a.com/p", SharedUrl.extract("(see https://a.com/p)."))
        assertEquals("https://a.com/p", SharedUrl.extract("https://a.com/p!"))
    }

    @Test fun uppercaseSchemeAndHebrewTextAround() {
        assertEquals("HTTPS://A.COM/x", SharedUrl.extract("דף מעניין HTTPS://A.COM/x"))
    }

    @Test fun noAddressMeansNull() {
        assertNull(SharedUrl.extract(null))
        assertNull(SharedUrl.extract(""))
        assertNull(SharedUrl.extract("just words"))
        assertNull(SharedUrl.extract("ftp://files.example/x"))
        assertNull(SharedUrl.extract("mailto:a@b.com"))
        assertNull(SharedUrl.extract("javascript:alert(1)"))
    }

    @Test fun anAbsurdlyLongAddressIsRefused() {
        assertNull(SharedUrl.extract("https://a.com/" + "x".repeat(3000)))
    }
}

class SiteRequestFactoryTest {
    private val factory = SiteRequestFactory(TestBundles.urls())
    private val day = LocalDate.of(2026, 11, 30)

    @Test fun theDraftIsAUrlRequestKeyedByTheHostWithoutWww() {
        val d = (factory.create("noa", "https://www.Example.com/path?q=1", day) as DraftResult.Ready).draft
        assertEquals("noa", d.memberId)
        assertEquals("url", d.kind)
        assertEquals("https://www.Example.com/path?q=1", d.target)
        assertEquals("example.com", d.targetKey)
    }

    @Test fun twoPagesOfOneSiteShareAKeySoTheyMerge() {
        val a = (factory.create("noa", "https://example.com/a", day) as DraftResult.Ready).draft
        val b = (factory.create("noa", "https://www.example.com/b", day) as DraftResult.Ready).draft
        assertEquals(a.targetKey, b.targetKey)
    }

    @Test fun differentSitesDoNotMerge() {
        val a = (factory.create("noa", "https://a.com/", day) as DraftResult.Ready).draft
        val b = (factory.create("noa", "https://b.com/", day) as DraftResult.Ready).draft
        assertNotEquals(a.targetKey, b.targetKey)
    }

    @Test fun internationalNamesKeyByTheirAsciiForm() {
        val d = (factory.create("noa", "https://בדיקה.example/", day) as DraftResult.Ready).draft
        assertEquals(true, d.targetKey.startsWith("xn--"))
    }

    @Test fun whatIsNotAWebAddressIsRefused() {
        for (bad in listOf("mailto:a@b.com", "javascript:alert(1)", "file:///etc/passwd", "not a url", "", "https://" + "a".repeat(3000)))
            assertIs<DraftResult.NotAWebAddress>(factory.create("noa", bad, day), bad.take(30))
    }
}

class ShareOutcomeTest {
    @Test fun everyHubOutcomeHasAnOutcomeAndAHebrewText() {
        val expected = mapOf(
            RequestOutcome.Created to ShareOutcome.Sent, RequestOutcome.Merged to ShareOutcome.Merged,
            RequestOutcome.RateLimited to ShareOutcome.RateLimited, RequestOutcome.Cooldown to ShareOutcome.Cooldown,
            RequestOutcome.Queued to ShareOutcome.Queued,
        )
        for (o in RequestOutcome.entries) assertEquals(expected.getValue(o), ShareOutcome.of(o))
        val texts = ShareOutcome.entries.map { ShareTexts.of(it) }
        assertEquals(texts.size, texts.toSet().size, "each outcome has its own message")
    }
}
