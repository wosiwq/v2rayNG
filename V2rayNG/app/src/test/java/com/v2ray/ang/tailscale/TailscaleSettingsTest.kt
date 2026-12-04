package com.v2ray.ang.tailscale

import com.tencent.mmkv.MMKV
import com.v2ray.ang.handler.MmkvManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.reset
import org.mockito.kotlin.whenever

class TailscaleSettingsTest {

    @BeforeEach
    fun clearSettings() {
        settingsValues.clear()
        reset(settingsStorage)
        whenever(settingsStorage.encode(any<String>(), any<String>())).thenAnswer {
            settingsValues[it.getArgument(0)] = it.getArgument(1)
            true
        }
        whenever(settingsStorage.encode(any<String>(), any<Boolean>())).thenAnswer {
            settingsValues[it.getArgument(0)] = it.getArgument(1)
            true
        }
    }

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

    @Test
    fun sanitizeHostnameMatchesGoRules() {
        assertEquals("sdk-gphone64-arm64", TailscaleSettings.sanitizeHostname("sdk_gphone64.arm64"))
        assertEquals("Pixel-9-Pro", TailscaleSettings.sanitizeHostname("Pixel 9 Pro"))
        assertEquals("", TailscaleSettings.sanitizeHostname("张三的手机"))
        assertEquals("a".repeat(63), TailscaleSettings.sanitizeHostname("a".repeat(70)))
    }

    @Test
    fun effectiveHostnameFallsBackAfterEmptySanitizedCandidates() {
        assertEquals(
            "Pixel-9-Pro",
            TailscaleSettings.effectiveHostname("张三的手机", "Pixel 9 Pro", "sdk_gphone64_arm64"),
        )
        assertEquals(
            "sdk-gphone64-arm64",
            TailscaleSettings.effectiveHostname("", "中文设备", "sdk_gphone64_arm64"),
        )
        assertEquals("android", TailscaleSettings.effectiveHostname("中文", "设备", ""))
    }

    @Test
    fun writeFunctionsPersistThroughTailscaleSettings() {
        TailscaleSettings.setEnabled(true)
        TailscaleSettings.setHostname("  phone  ")
        TailscaleSettings.setControlUrl("https://headscale.example.com")
        TailscaleSettings.setAuthKey("  tskey-auth  ")
        TailscaleSettings.setAcceptRoutes(false)
        TailscaleSettings.setSocksPort(11808)
        TailscaleSettings.setDnsPort(15353)

        assertEquals(true, settingsValues[TailscaleSettings.PREF_ENABLED])
        assertEquals("phone", settingsValues[TailscaleSettings.PREF_HOSTNAME])
        assertEquals("https://headscale.example.com", settingsValues[TailscaleSettings.PREF_CONTROL_URL])
        assertEquals("tskey-auth", settingsValues[TailscaleSettings.PREF_AUTH_KEY])
        assertEquals(false, settingsValues[TailscaleSettings.PREF_ACCEPT_ROUTES])
        assertEquals("11808", settingsValues[TailscaleSettings.PREF_SOCKS_PORT])
        assertEquals("15353", settingsValues[TailscaleSettings.PREF_DNS_PORT])
    }

    companion object {
        private lateinit var settingsStorage: MMKV
        private val settingsValues = mutableMapOf<String, Any>()

        @BeforeAll
        @JvmStatic
        fun initializeSettingsStorage() {
            mockStatic(MMKV::class.java).use {
                it.`when`<MMKV> { MMKV.mmkvWithID("SETTING", MMKV.MULTI_PROCESS_MODE) }
                    .thenReturn(mock())
                val delegate = MmkvManager::class.java.getDeclaredField("settingsStorage\$delegate")
                delegate.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                settingsStorage = (delegate.get(null) as Lazy<MMKV>).value
            }
        }
    }
}
