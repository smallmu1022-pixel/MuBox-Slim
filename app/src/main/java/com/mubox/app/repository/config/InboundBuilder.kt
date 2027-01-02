package com.mubox.app.repository.config

import com.mubox.app.model.AppSettings
import com.mubox.app.model.Inbound
import com.mubox.app.model.TrafficCaptureMode
import com.mubox.app.model.IpVersionMode
import com.mubox.app.model.RootAppRoutingPlan
import com.mubox.app.service.tun.VpnTunAddressPlanner

object InboundBuilder {
    const val ROOT_REDIRECT_PORT_IPV4 = 1536
    const val ROOT_REDIRECT_PORT_IPV6 = 1537
    const val ROOT_TPROXY_PORT_IPV4 = 1538
    const val ROOT_TPROXY_PORT_IPV6 = 1539
    const val ROOT_REDIRECT_TAG_IPV4 = "redirect-in-v4"
    const val ROOT_REDIRECT_TAG_IPV6 = "redirect-in-v6"
    const val ROOT_TPROXY_TAG_IPV4 = "tproxy-in-v4"
    const val ROOT_TPROXY_TAG_IPV6 = "tproxy-in-v6"

    fun build(
        settings: AppSettings,
        rootRoutingPlan: RootAppRoutingPlan? = null
    ): List<Inbound> {
        val inbounds = mutableListOf<Inbound>()

        // Root transparent mode captures traffic through redirect/tproxy. A mixed
        // listener is not part of that data plane and can collide with another
        // sing-box process on the default local proxy port.
        if (settings.proxyPort > 0 && settings.resolvedTrafficCaptureMode() != TrafficCaptureMode.ROOT_TRANSPARENT) {
            inbounds += mixedInbound(
                listen = if (settings.allowLan) "0.0.0.0" else "127.0.0.1",
                port = settings.proxyPort
            )
        }

        when (settings.resolvedTrafficCaptureMode()) {
            TrafficCaptureMode.VPN -> inbounds += tunInbound(settings)
            TrafficCaptureMode.ROOT_TRANSPARENT -> {
                inbounds += rootInbounds(settings.ipVersionMode)
                rootRoutingPlan?.let { inbounds += rootLaneInbounds(it) }
            }
            TrafficCaptureMode.PROXY_ONLY -> if (settings.proxyPort <= 0) {
                inbounds += mixedInbound("127.0.0.1", 2080)
            }
        }

        return inbounds
    }

    private fun tunInbound(settings: AppSettings): Inbound = Inbound(
        type = "tun",
        tag = "tun-in",
        addressRaw = VpnTunAddressPlanner.build(settings.ipVersionMode).cidrAddresses,
        mtu = settings.tunMtu,
        autoRoute = settings.autoRoute,
        strictRoute = true, // 安卓不生效且无开关，固定 true 与旧默认一致
        // 显式钉 system 栈，防上游改默认漂移；精简内核不带 gVisor。
        // 显式写死防上游默认漂移；诊断页 TUN stack 行可核验真生效。
        stack = "system",
        // UDP NAT 回收 5m -> 120s：省电省内存；QUIC 默认屏蔽，
        // 通话/游戏长连接真机验证不断流才保留。
        udpTimeout = "120s",
        gso = null
    )

    private fun rootInbounds(ipVersionMode: IpVersionMode): List<Inbound> = buildList {
        if (ipVersionMode != IpVersionMode.IPV6_ONLY) {
            add(redirectInbound(ROOT_REDIRECT_TAG_IPV4, "0.0.0.0", ROOT_REDIRECT_PORT_IPV4))
            add(tproxyInbound(ROOT_TPROXY_TAG_IPV4, "0.0.0.0", ROOT_TPROXY_PORT_IPV4))
        }
        if (ipVersionMode != IpVersionMode.IPV4_ONLY) {
            add(redirectInbound(ROOT_REDIRECT_TAG_IPV6, "::", ROOT_REDIRECT_PORT_IPV6))
            add(tproxyInbound(ROOT_TPROXY_TAG_IPV6, "::", ROOT_TPROXY_PORT_IPV6))
        }
    }

    private fun rootLaneInbounds(plan: RootAppRoutingPlan): List<Inbound> = buildList {
        plan.lanes.sortedBy { it.slot }.forEach { lane ->
            if (plan.proxyIpv4) {
                add(redirectInbound(lane.tcpInboundIpv4, "0.0.0.0", lane.tcpPortIpv4))
                add(tproxyInbound(lane.udpInboundIpv4, "0.0.0.0", lane.udpPortIpv4))
            }
            if (plan.proxyIpv6) {
                add(redirectInbound(lane.tcpInboundIpv6, "::", lane.tcpPortIpv6))
                add(tproxyInbound(lane.udpInboundIpv6, "::", lane.udpPortIpv6))
            }
        }
    }

    private fun tproxyInbound(tag: String, listen: String, port: Int): Inbound = Inbound(
        type = "tproxy",
        tag = tag,
        listen = listen,
        listenPort = port,
        network = "udp",
        udpTimeout = "5m",
        reuseAddr = true
    )

    private fun redirectInbound(tag: String, listen: String, port: Int): Inbound = Inbound(
        type = "redirect",
        tag = tag,
        listen = listen,
        listenPort = port,
        reuseAddr = true
    )

    private fun mixedInbound(listen: String, port: Int): Inbound = Inbound(
        type = "mixed",
        tag = "mixed-in",
        listen = listen,
        listenPort = port,
        reuseAddr = true
    )
}
