package com.v2ray.ang.tailscale

import android.net.VpnService
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.handler.SettingsManager
import java.net.InetAddress

/**
 * Splits tailnet traffic out of the proxy.
 *
 * v2rayNG keeps Android's only VpnService. The embedded Tailscale node runs in
 * userspace (tsnet) and listens on loopback; Xray sends tailnet destinations to
 * that SOCKS5 listener while everything else keeps following the user's rules.
 * MagicDNS names are resolved by the bridge's DNS listener through a
 * domain-scoped DNS server entry.
 */
object TailscaleConfigInjector {
    private const val DNS_OUT = "dns-out"
    private const val DNS_SERVER_TAG = "tailscale-dns"

    /** The bypass-LAN route list leaves out CGNAT / ULA, where the tailnet lives. */
    fun addBypassLanRoutes(builder: VpnService.Builder, ipv6: Boolean) {
        if (!TailscaleSettings.isEnabled()) return
        if (ipv6) {
            builder.addRoute(TailscaleSettings.ROUTE_V6, TailscaleSettings.ROUTE_V6_PREFIX)
        } else {
            builder.addRoute(TailscaleSettings.ROUTE_V4, TailscaleSettings.ROUTE_V4_PREFIX)
        }
        if (!TailscaleSettings.isAcceptRoutes()) return
        TailscaleSettings.getRoutes().forEach { route ->
            val separator = route.lastIndexOf('/')
            if (separator <= 0) return@forEach
            val address = route.substring(0, separator)
            val prefix = route.substring(separator + 1).toIntOrNull() ?: return@forEach
            try {
                val isIpv6Route = InetAddress.getByName(address).address.size == 16
                if (isIpv6Route == ipv6) builder.addRoute(address, prefix)
            } catch (_: Exception) {
                // The bridge only persists valid prefixes, so malformed legacy values are ignored.
            }
        }
    }

    data class Options(
        val socksPort: Int,
        val dnsPort: Int,
        val domains: List<String>,
        val routeAll: Boolean,
        val vpnMode: Boolean,
        val hevTun: Boolean,
        val subnetRoutes: List<String> = emptyList(),
        val socksCredentials: Pair<String, String>? = null,
    )

    fun apply(v2rayConfig: V2rayConfig) {
        if (!TailscaleSettings.isEnabled()) return
        inject(
            v2rayConfig,
            Options(
                socksPort = TailscaleSettings.getSocksPort(),
                dnsPort = TailscaleSettings.getDnsPort(),
                domains = TailscaleSettings.getDomains(),
                routeAll = TailscaleSettings.isExitNodeSelected(),
                vpnMode = SettingsManager.isVpnMode(),
                hevTun = SettingsManager.isUsingHevTun(),
                subnetRoutes = if (TailscaleSettings.isAcceptRoutes()) TailscaleSettings.getRoutes() else emptyList(),
                socksCredentials = TailscaleSettings.getSocksCredentials(),
            )
        )
    }

    /** Pure config rewrite; [Options.routeAll] already requires a selected exit node. */
    fun inject(v2rayConfig: V2rayConfig, options: Options) {
        val socksPort = options.socksPort
        val dnsPort = options.dnsPort
        val domains = options.domains
        val ipRoutes = (TailscaleSettings.TAILNET_CIDRS + options.subnetRoutes).distinct()
        val rules = v2rayConfig.routing.rules
        val existingDnsHijacks = rules.filter { it.outboundTag == DNS_OUT && it.port == "53" }
        val userRules = rules.filterNot { rule ->
            rule.outboundTag == TailscaleSettings.OUTBOUND_TAG ||
                (rule.outboundTag == DNS_OUT && rule.port == "53") ||
                isTailscaleDnsRule(rule)
        }

        v2rayConfig.outbounds.removeAll { it.tag == TailscaleSettings.OUTBOUND_TAG }
        val credentials = options.socksCredentials
        v2rayConfig.outbounds.add(
            V2rayConfig.OutboundBean(
                tag = TailscaleSettings.OUTBOUND_TAG,
                protocol = "socks",
                settings = V2rayConfig.OutboundBean.OutSettingsBean(
                    address = AppConfig.LOOPBACK,
                    port = socksPort,
                    user = credentials?.first,
                    pass = credentials?.second,
                ),
                streamSettings = null,
                mux = null
            )
        )

        // MagicDNS names must reach the bridge resolver even when v2rayNG's
        // local-DNS option is off, so hijack port 53 the same way configureLocalDns does.
        val dnsHijacks = if (options.vpnMode && existingDnsHijacks.isEmpty()) {
            val inboundTag = if (options.hevTun) "socks" else "tun"
            listOf(
                V2rayConfig.RoutingBean.RulesBean(
                    inboundTag = arrayListOf(inboundTag),
                    outboundTag = DNS_OUT,
                    port = "53"
                )
            )
        } else {
            existingDnsHijacks
        }
        if (options.vpnMode && existingDnsHijacks.isEmpty()
            && v2rayConfig.outbounds.none { it.protocol == "dns" && it.tag == DNS_OUT }) {
            v2rayConfig.outbounds.add(
                V2rayConfig.OutboundBean(
                    protocol = "dns",
                    tag = DNS_OUT,
                    settings = null,
                    streamSettings = null,
                    mux = null
                )
            )
        }

        val protectedRules = userRules.filter(::isProtectedDirectOrBlockedRule)
        val otherRules = userRules.filterNot(::isProtectedDirectOrBlockedRule)
        rules.clear()
        rules.add(
            V2rayConfig.RoutingBean.RulesBean(
                inboundTag = arrayListOf(DNS_SERVER_TAG),
                outboundTag = AppConfig.TAG_DIRECT,
            )
        )
        rules.addAll(dnsHijacks)
        rules.add(
            V2rayConfig.RoutingBean.RulesBean(
                domain = ArrayList(domains),
                outboundTag = TailscaleSettings.OUTBOUND_TAG,
            )
        )
        rules.add(
            V2rayConfig.RoutingBean.RulesBean(
                ip = ArrayList(ipRoutes),
                outboundTag = TailscaleSettings.OUTBOUND_TAG,
            )
        )
        if (options.routeAll) {
            rules.addAll(protectedRules)
            rules.add(
                V2rayConfig.RoutingBean.RulesBean(
                    network = "tcp,udp",
                    outboundTag = TailscaleSettings.OUTBOUND_TAG,
                )
            )
            rules.addAll(otherRules)
        } else {
            rules.addAll(userRules)
        }

        val dns = v2rayConfig.dns ?: return
        val servers = dns.servers ?: ArrayList<Any>().also { dns.servers = it }
        servers.removeAll {
            it is V2rayConfig.DnsBean.ServersBean &&
                (it.tag == DNS_SERVER_TAG || (it.address == AppConfig.LOOPBACK && it.port == dnsPort))
        }
        servers.add(
            0,
            V2rayConfig.DnsBean.ServersBean(
                address = AppConfig.LOOPBACK,
                port = dnsPort,
                domains = ArrayList(domains),
                skipFallback = true,
                // Tailnet names exist only here: an empty or NXDOMAIN answer is final, never retried on public DNS.
                finalQuery = true,
                tag = DNS_SERVER_TAG,
            )
        )
    }

    private fun isTailscaleDnsRule(rule: V2rayConfig.RoutingBean.RulesBean): Boolean =
        rule.inboundTag?.contains(DNS_SERVER_TAG) == true

    private fun isProtectedDirectOrBlockedRule(rule: V2rayConfig.RoutingBean.RulesBean): Boolean {
        if (rule.outboundTag == AppConfig.TAG_BLOCKED) return true
        if (rule.outboundTag != AppConfig.TAG_DIRECT) return false
        val privateIp = rule.ip.orEmpty().any { ip ->
            ip == AppConfig.GEOIP_PRIVATE ||
                ip.endsWith(":private") ||
                ip in PRIVATE_CIDRS
        }
        val privateDomain = rule.domain.orEmpty().any { domain ->
            domain == AppConfig.GEOSITE_PRIVATE || domain.endsWith(":private")
        }
        return privateIp || privateDomain
    }

    private val PRIVATE_CIDRS = setOf(
        "0.0.0.0/8",
        "10.0.0.0/8",
        "127.0.0.0/8",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "224.0.0.0/4",
        "240.0.0.0/4",
        "::1/128",
        "fc00::/7",
        "fe80::/10",
        "ff00::/8",
    )
}
