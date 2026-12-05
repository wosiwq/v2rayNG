package com.v2ray.ang.tailscale

import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.V2rayConfig.RoutingBean.RulesBean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TailscaleConfigInjectorTest {

    private val domains = listOf("domain:ts.net", "domain:corp.example")

    private fun options(
        socksPort: Int = 11808,
        dnsPort: Int = 15353,
        routeAll: Boolean = false,
        vpnMode: Boolean = false,
        hevTun: Boolean = false,
        subnetRoutes: List<String> = emptyList(),
        socksCredentials: Pair<String, String>? = null,
    ) = TailscaleConfigInjector.Options(
        socksPort = socksPort,
        dnsPort = dnsPort,
        domains = domains,
        routeAll = routeAll,
        vpnMode = vpnMode,
        hevTun = hevTun,
        subnetRoutes = subnetRoutes,
        socksCredentials = socksCredentials,
    )

    private fun config(
        rules: List<RulesBean> = emptyList(),
        outbounds: List<V2rayConfig.OutboundBean> = listOf(
            V2rayConfig.OutboundBean(protocol = "vless", tag = "proxy"),
            V2rayConfig.OutboundBean(protocol = "freedom", tag = "direct"),
        ),
        dns: V2rayConfig.DnsBean? = null,
    ) = V2rayConfig(
        log = V2rayConfig.LogBean(),
        inbounds = ArrayList(),
        outbounds = ArrayList(outbounds),
        dns = dns,
        routing = V2rayConfig.RoutingBean(domainStrategy = "IPIfNonMatch", rules = ArrayList(rules)),
    )

    private fun dnsHijack(inboundTag: String = "tun") = RulesBean(
        inboundTag = arrayListOf(inboundTag),
        outboundTag = "dns-out",
        port = "53",
    )

    private fun userRule(tag: String) = RulesBean(domain = listOf("geosite:$tag"), outboundTag = "direct")

    private fun blockRule() = RulesBean(domain = listOf("domain:blocked.example"), outboundTag = "block")

    private fun privateDirectRule() = RulesBean(
        ip = listOf("geoip:private"),
        outboundTag = "direct",
    )

    private fun V2rayConfig.tailscaleOutbounds() = outbounds.filter { it.tag == "tailscale" }
    private fun V2rayConfig.tailscaleRules() = routing.rules.filter { it.outboundTag == "tailscale" }

    @Test
    fun addsLoopbackSocksOutbound() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(socksPort = 12345))

        val ob = cfg.tailscaleOutbounds().single()
        assertEquals("socks", ob.protocol)
        assertEquals("127.0.0.1", ob.settings?.address)
        assertEquals(12345, ob.settings?.port)
        assertNull(ob.settings?.user)
        assertNull(ob.settings?.pass)
        assertNull(ob.streamSettings)
        assertNull(ob.mux)
    }

    @Test
    fun addsSocksCredentialsWhenProvided() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(socksCredentials = "ts-user" to "ts-pass"))

        val settings = cfg.tailscaleOutbounds().single().settings
        assertEquals("ts-user", settings?.user)
        assertEquals("ts-pass", settings?.pass)
    }

    @Test
    fun repeatedInjectKeepsSingleOutboundAndRules() {
        val cfg = config(rules = listOf(userRule("a")))
        val opts = options(routeAll = true, vpnMode = true)
        TailscaleConfigInjector.inject(cfg, opts)
        val rulesAfterFirst = cfg.routing.rules.toList()
        TailscaleConfigInjector.inject(cfg, opts)

        assertEquals(1, cfg.tailscaleOutbounds().size)
        assertEquals(3, cfg.tailscaleRules().size)
        assertEquals(rulesAfterFirst, cfg.routing.rules.toList())
        assertEquals(1, cfg.outbounds.count { it.tag == "dns-out" })
    }

    @Test
    fun reinjectUpdatesSocksPort() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(socksPort = 1111))
        TailscaleConfigInjector.inject(cfg, options(socksPort = 2222))

        assertEquals(2222, cfg.tailscaleOutbounds().single().settings?.port)
    }

    @Test
    fun subnetRoutesAreAddedToTailnetRule() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(subnetRoutes = listOf("192.168.50.0/24")))

        assertEquals(
            listOf("100.64.0.0/10", "fd7a:115c:a1e0::/48", "100.100.100.100/32", "192.168.50.0/24"),
            cfg.tailscaleRules().single { it.ip != null }.ip,
        )
    }

    @Test
    fun tailnetRulesCarryDomainsAndCidrs() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options())

        val rules = cfg.tailscaleRules()
        assertEquals(2, rules.size)
        assertEquals(domains, rules[0].domain)
        assertNull(rules[0].ip)
        assertEquals(
            listOf("100.64.0.0/10", "fd7a:115c:a1e0::/48", "100.100.100.100/32"),
            rules[1].ip,
        )
        assertNull(rules[1].domain)
    }

    @Test
    fun tailnetRulesGoAfterDnsHijackAndBeforeUserRules() {
        val first = userRule("first")
        val second = userRule("second")
        val cfg = config(rules = listOf(dnsHijack("tun"), dnsHijack("socks"), first, second))
        TailscaleConfigInjector.inject(cfg, options(vpnMode = true))

        val rules = cfg.routing.rules
        assertEquals(7, rules.size)
        assertEquals("direct", rules[0].outboundTag)
        assertEquals(listOf("tailscale-dns"), rules[0].inboundTag)
        assertEquals("dns-out", rules[1].outboundTag)
        assertEquals("dns-out", rules[2].outboundTag)
        assertEquals(domains, rules[3].domain)
        assertEquals("tailscale", rules[3].outboundTag)
        assertEquals(TailscaleSettings.TAILNET_CIDRS, rules[4].ip)
        assertEquals("tailscale", rules[4].outboundTag)
        assertEquals(first, rules[5])
        assertEquals(second, rules[6])
    }

    @Test
    fun withoutDnsHijackAndNonVpnTailnetRulesComeFirst() {
        val user = userRule("x")
        val cfg = config(rules = listOf(user))
        TailscaleConfigInjector.inject(cfg, options(vpnMode = false))

        val rules = cfg.routing.rules
        assertEquals(4, rules.size)
        assertEquals("direct", rules[0].outboundTag)
        assertEquals(listOf("tailscale-dns"), rules[0].inboundTag)
        assertEquals("tailscale", rules[1].outboundTag)
        assertEquals("tailscale", rules[2].outboundTag)
        assertEquals(user, rules[3])
    }

    @Test
    fun vpnModeWithHevTunAddsSocksInboundHijack() {
        val cfg = config(rules = listOf(userRule("x")))
        TailscaleConfigInjector.inject(cfg, options(vpnMode = true, hevTun = true))

        assertEquals("direct", cfg.routing.rules[0].outboundTag)
        assertEquals(listOf("tailscale-dns"), cfg.routing.rules[0].inboundTag)
        assertEquals("dns-out", cfg.routing.rules[1].outboundTag)
        assertEquals("53", cfg.routing.rules[1].port)
        assertEquals(listOf("socks"), cfg.routing.rules[1].inboundTag)
        assertEquals("tailscale", cfg.routing.rules[2].outboundTag)
        assertEquals("tailscale", cfg.routing.rules[3].outboundTag)
    }

    @Test
    fun vpnModeWithoutHevTunAddsTunInboundHijack() {
        val cfg = config(rules = listOf(userRule("x")))
        TailscaleConfigInjector.inject(cfg, options(vpnMode = true, hevTun = false))

        val hijack = cfg.routing.rules[1]
        assertEquals("direct", cfg.routing.rules[0].outboundTag)
        assertEquals(listOf("tailscale-dns"), cfg.routing.rules[0].inboundTag)
        assertEquals("dns-out", hijack.outboundTag)
        assertEquals("53", hijack.port)
        assertEquals(listOf("tun"), hijack.inboundTag)
    }

    @Test
    fun vpnModeAddsDnsOutOutbound() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(vpnMode = true))

        val dnsOut = cfg.outbounds.single { it.tag == "dns-out" }
        assertEquals("dns", dnsOut.protocol)
    }

    @Test
    fun vpnModeDoesNotDuplicateExistingDnsOut() {
        val cfg = config(
            outbounds = listOf(
                V2rayConfig.OutboundBean(protocol = "vless", tag = "proxy"),
                V2rayConfig.OutboundBean(protocol = "dns", tag = "dns-out"),
            )
        )
        TailscaleConfigInjector.inject(cfg, options(vpnMode = true))

        assertEquals(1, cfg.outbounds.count { it.tag == "dns-out" })
    }

    @Test
    fun existingPort53HijackIsNotDuplicated() {
        val cfg = config(rules = listOf(dnsHijack("socks"), userRule("x")))
        TailscaleConfigInjector.inject(cfg, options(vpnMode = true, hevTun = false))

        assertEquals(1, cfg.routing.rules.count { it.outboundTag == "dns-out" })
        assertEquals(listOf("tailscale-dns"), cfg.routing.rules[0].inboundTag)
        assertEquals(listOf("socks"), cfg.routing.rules[1].inboundTag)
        // Existing rule means no dns-out outbound is added by the injector.
        assertTrue(cfg.outbounds.none { it.tag == "dns-out" })
    }

    @Test
    fun nonVpnModeDoesNotAddDnsHijack() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(vpnMode = false))

        assertTrue(cfg.routing.rules.none { it.outboundTag == "dns-out" })
        assertTrue(cfg.outbounds.none { it.tag == "dns-out" })
    }

    @Test
    fun routeAllAddsCatchAllRuleAfterTailnetRules() {
        val user = userRule("x")
        val cfg = config(rules = listOf(dnsHijack(), user))
        TailscaleConfigInjector.inject(cfg, options(routeAll = true, vpnMode = true))

        val rules = cfg.routing.rules
        assertEquals(6, rules.size)
        assertEquals("direct", rules[0].outboundTag)
        assertEquals(domains, rules[2].domain)
        assertEquals(TailscaleSettings.TAILNET_CIDRS, rules[3].ip)
        assertEquals("tcp,udp", rules[4].network)
        assertEquals("tailscale", rules[4].outboundTag)
        assertNull(rules[4].ip)
        assertNull(rules[4].domain)
        assertEquals(user, rules[5])
    }

    @Test
    fun routeAllKeepsBlockAndPrivateRulesBeforeCatchAll() {
        val first = userRule("first")
        val block = blockRule()
        val privateDirect = privateDirectRule()
        val cfg = config(rules = listOf(first, block, privateDirect))

        TailscaleConfigInjector.inject(cfg, options(routeAll = true))

        val rules = cfg.routing.rules
        assertEquals(listOf("tailscale-dns"), rules[0].inboundTag)
        assertEquals(block, rules[3])
        assertEquals(privateDirect, rules[4])
        assertEquals("tcp,udp", rules[5].network)
        assertEquals(first, rules[6])
    }

    @Test
    fun routeAllKeepsBundledPrivateIpAndDomainRulesBeforeCatchAll() {
        val first = userRule("first")
        val privateIp = RulesBean(ip = listOf("ext:geoip-only-cn-private.dat:private"), outboundTag = "direct")
        val privateDomain = RulesBean(domain = listOf("geosite:private"), outboundTag = "direct")
        val cfg = config(rules = listOf(first, privateDomain, privateIp))

        TailscaleConfigInjector.inject(cfg, options(routeAll = true))

        val rules = cfg.routing.rules
        assertEquals(privateDomain, rules[3])
        assertEquals(privateIp, rules[4])
        assertEquals("tcp,udp", rules[5].network)
        assertEquals(first, rules[6])
    }

    @Test
    fun tailscaleDnsRulePrecedesDnsModuleProxyRule() {
        val dnsModuleRule = RulesBean(
            inboundTag = arrayListOf("dns-module"),
            outboundTag = "proxy",
        )
        val cfg = config(rules = listOf(dnsModuleRule))

        TailscaleConfigInjector.inject(cfg, options())

        assertEquals(listOf("tailscale-dns"), cfg.routing.rules[0].inboundTag)
        assertEquals("direct", cfg.routing.rules[0].outboundTag)
        assertEquals(dnsModuleRule, cfg.routing.rules[3])
    }

    @Test
    fun routeAllFalseHasNoCatchAllRule() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(routeAll = false))

        assertTrue(cfg.routing.rules.none { it.network != null })
        assertEquals(2, cfg.tailscaleRules().size)
    }

    @Test
    fun routeAllToggleOffRemovesPreviousCatchAll() {
        val cfg = config()
        TailscaleConfigInjector.inject(cfg, options(routeAll = true))
        TailscaleConfigInjector.inject(cfg, options(routeAll = false))

        assertEquals(2, cfg.tailscaleRules().size)
        assertTrue(cfg.routing.rules.none { it.network != null })
    }

    @Test
    fun dnsServerInsertedFirstWithDomainsAndSkipFallback() {
        val existing = V2rayConfig.DnsBean.ServersBean(address = "8.8.8.8")
        val cfg = config(dns = V2rayConfig.DnsBean(servers = arrayListOf("1.1.1.1", existing)))
        TailscaleConfigInjector.inject(cfg, options(dnsPort = 15353))

        val servers = cfg.dns!!.servers!!
        assertEquals(3, servers.size)
        val ts = servers[0] as V2rayConfig.DnsBean.ServersBean
        assertEquals("127.0.0.1", ts.address)
        assertEquals(15353, ts.port)
        assertEquals(domains, ts.domains)
        assertEquals(true, ts.skipFallback)
        assertEquals(true, ts.finalQuery)
        assertEquals("tailscale-dns", ts.tag)
        assertEquals("1.1.1.1", servers[1])
        assertEquals(existing, servers[2])
    }

    @Test
    fun dnsServerNotDuplicatedOnRepeatedInject() {
        val cfg = config(dns = V2rayConfig.DnsBean(servers = arrayListOf("1.1.1.1")))
        TailscaleConfigInjector.inject(cfg, options(dnsPort = 15353))
        TailscaleConfigInjector.inject(cfg, options(dnsPort = 15353))

        val servers = cfg.dns!!.servers!!
        assertEquals(2, servers.size)
        assertEquals(1, servers.count { it is V2rayConfig.DnsBean.ServersBean && it.address == "127.0.0.1" })
    }

    @Test
    fun dnsWithNullServersGetsServerList() {
        val cfg = config(dns = V2rayConfig.DnsBean(servers = null))
        TailscaleConfigInjector.inject(cfg, options())

        val servers = cfg.dns!!.servers
        assertNotNull(servers)
        assertEquals(1, servers!!.size)
    }

    @Test
    fun nullDnsDoesNotCrashAndStaysNull() {
        val cfg = config(dns = null)
        TailscaleConfigInjector.inject(cfg, options(vpnMode = true, routeAll = true))

        assertNull(cfg.dns)
        // Routing and outbound work still done before the dns early return.
        assertEquals(1, cfg.tailscaleOutbounds().size)
        assertEquals(3, cfg.tailscaleRules().size)
    }
}
