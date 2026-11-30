package com.webfilter.hubclient

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PairingUriTest {
    @Test
    fun parsesTheQrFormatWithTwoAddressesAndAName() {
        val target = PairingUri.parse("webfilter://pair?h=192.168.1.20,10.0.0.5,Parents-PC&p=47800&c=ABCD-EFGH-JKMN")
        assertEquals(listOf("192.168.1.20:47800", "10.0.0.5:47800"), target.hosts)
        assertEquals("Parents-PC", target.hubName)
        assertEquals("ABCD-EFGH-JKMN", target.code)
    }

    @Test
    fun portDefaultsAndCanBeChanged() {
        assertEquals(listOf("192.168.1.20:47800"), PairingUri.parse("webfilter://pair?h=192.168.1.20,x&c=ABCDEFGHJKMN").hosts)
        assertEquals(listOf("192.168.1.20:5000"), PairingUri.parse("webfilter://pair?h=192.168.1.20,x&p=5000&c=ABCDEFGHJKMN").hosts)
    }

    @Test
    fun aQrWithoutANameIsAllAddresses() {
        val target = PairingUri.parse("webfilter://pair?h=192.168.1.20,10.0.0.5&c=ABCDEFGHJKMN")
        assertEquals(listOf("192.168.1.20:47800", "10.0.0.5:47800"), target.hosts)
        assertNull(target.hubName)
    }

    @Test
    fun percentEscapesInTheNameAreDecodedAndAPlusStaysAPlus() {
        assertEquals("Mom's PC", PairingUri.parse("webfilter://pair?h=192.168.1.20,Mom%27s%20PC&c=ABCDEFGHJKMN").hubName)
        assertEquals("a+b", PairingUri.parse("webfilter://pair?h=192.168.1.20,a%2Bb&c=ABCDEFGHJKMN").hubName)
        assertEquals("a+b", PairingUri.parse("webfilter://pair?h=192.168.1.20,a+b&c=ABCDEFGHJKMN").hubName)
    }

    @Test
    fun ipv6AddressesGetBrackets() {
        val target = PairingUri.parse("webfilter://pair?h=fd00::1,192.168.1.20,Hub&c=ABCDEFGHJKMN")
        assertEquals(listOf("[fd00::1]:47800", "192.168.1.20:47800"), target.hosts)
        assertEquals(listOf("[fd00::1]:47800"), PairingUri.parse("webfilter://pair?h=[fd00::1],Hub&c=ABCDEFGHJKMN").hosts)
    }

    @Test
    fun theSchemeIsCaseInsensitiveAndSurroundingSpaceIsIgnored() {
        assertEquals(1, PairingUri.parse("  WebFilter://pair?h=1.2.3.4,N&c=abcd-efgh-jkmn \n").hosts.size)
    }

    @Test
    fun rejectsMalformedInput() {
        val bad = listOf(
            "https://pair?h=1.2.3.4&c=ABCDEFGHJKMN",
            "webfilter://pair?c=ABCDEFGHJKMN",
            "webfilter://pair?h=1.2.3.4",
            "webfilter://pair?h=1.2.3.4&c=ABCD-EFGH-JKM",
            "webfilter://pair?h=OnlyAName&c=ABCDEFGHJKMN",
            "webfilter://pair?h=1.2.3.4&p=0&c=ABCDEFGHJKMN",
            "webfilter://pair?h=1.2.3.4&p=70000&c=ABCDEFGHJKMN",
            "webfilter://pair?h=1.2.3.4&p=abc&c=ABCDEFGHJKMN",
            "webfilter://pair?h=a-host,1.2.3.4,Name&c=ABCDEFGHJKMN",
            "",
        )
        for (text in bad) assertFailsWith<IllegalArgumentException>(text) { PairingUri.parse(text) }
    }

    @Test
    fun manualEntryTakesAnAddressWithOrWithoutPort() {
        assertEquals(listOf("192.168.1.5:47800"), PairingTarget.manual("192.168.1.5", "ABCD-EFGH-JKMN").hosts)
        assertEquals(listOf("192.168.1.5:9000"), PairingTarget.manual(" 192.168.1.5:9000 ", "ABCD-EFGH-JKMN").hosts)
        assertEquals(listOf("[fd00::1]:9000"), PairingTarget.manual("[fd00::1]:9000", "ABCD-EFGH-JKMN").hosts)
        assertFailsWith<IllegalArgumentException> { PairingTarget.manual("192.168.1.5", "short") }
    }
}
