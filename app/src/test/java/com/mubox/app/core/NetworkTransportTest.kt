package com.mubox.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkTransportTest {

    @Test
    fun singleTransportsMapToTheirLabels() {
        assertEquals("wifi", networkTransportLabel(wifi = true, cellular = false, ethernet = false, vpn = false))
        assertEquals("cellular", networkTransportLabel(wifi = false, cellular = true, ethernet = false, vpn = false))
        assertEquals("ethernet", networkTransportLabel(wifi = false, cellular = false, ethernet = true, vpn = false))
        assertEquals("vpn", networkTransportLabel(wifi = false, cellular = false, ethernet = false, vpn = true))
        assertEquals("unknown", networkTransportLabel(wifi = false, cellular = false, ethernet = false, vpn = false))
    }

    @Test
    fun physicalTransportWinsOverVpn() {
        // VPN over WiFi reports both transports; the physical leg is
        // the fault-localization signal.
        assertEquals("wifi", networkTransportLabel(wifi = true, cellular = false, ethernet = false, vpn = true))
        assertEquals("cellular", networkTransportLabel(wifi = false, cellular = true, ethernet = false, vpn = true))
        assertEquals("ethernet", networkTransportLabel(wifi = true, cellular = true, ethernet = true, vpn = true))
    }

    @Test
    fun wifiWinsOverCellularWhenBothPresent() {
        assertEquals("wifi", networkTransportLabel(wifi = true, cellular = true, ethernet = false, vpn = false))
    }
}
