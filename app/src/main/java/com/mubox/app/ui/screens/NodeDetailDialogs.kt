package com.mubox.app.ui.screens

import com.mubox.app.model.Outbound
import com.mubox.app.model.TlsConfig
import com.mubox.app.model.allHeaderValues
import com.mubox.app.model.asHttpHeaderMap

internal fun createEmptyOutbound(protocol: String): Outbound {
    val defaultPort = when (protocol) {
        "socks" -> 1080
        "http" -> 8080
        else -> 443
    }

    val needsTls = protocol in listOf("vless", "trojan", "hysteria2", "anytls")

    return Outbound(
        type = protocol,
        tag = "New-${protocol.uppercase()}",
        server = "",
        serverPort = defaultPort,
        tls = if (needsTls) TlsConfig(enabled = true) else null
    )
}
