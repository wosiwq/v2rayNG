package com.v2ray.ang.tailscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TailscaleSettingsTest {

    @Test
    fun mergeDomainsKeepsOrderAndDeduplicates() {
        val merged = TailscaleSettings.mergeDomains(
            auto = listOf("domain:tail1234.ts.net", "full:nas"),
            extra = listOf(" domain:corp.example ", "full:nas", ""),
        )
        assertEquals(listOf("domain:tail1234.ts.net", "full:nas", "domain:corp.example", "domain:ts.net"), merged)
    }

    @Test
    fun mergeDomainsAlwaysIncludesTsNet() {
        assertEquals(listOf("domain:ts.net"), TailscaleSettings.mergeDomains(emptyList(), emptyList()))
        assertEquals(listOf("domain:ts.net"), TailscaleSettings.mergeDomains(listOf("domain:ts.net"), listOf("domain:ts.net")))
    }

    @Test
    fun parseStringListToleratesBadInput() {
        assertEquals(emptyList<String>(), TailscaleSettings.parseStringList(null))
        assertEquals(emptyList<String>(), TailscaleSettings.parseStringList(""))
        assertEquals(emptyList<String>(), TailscaleSettings.parseStringList("{\"a\":1}"))
        assertEquals(emptyList<String>(), TailscaleSettings.parseStringList("[not json"))
        assertEquals(listOf("domain:a", "full:b"), TailscaleSettings.parseStringList("[\"domain:a\", {}, \"full:b\"]"))
    }

    @Test
    fun randomHexIs32LowercaseHexChars() {
        val a = TailscaleSettings.randomHex()
        val b = TailscaleSettings.randomHex()
        assertTrue(Regex("[0-9a-f]{32}").matches(a))
        assertNotEquals(a, b)
    }
}
