package com.airtv.receiver.vpn

import com.airtv.receiver.vpn.NetworkHandover.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkHandoverTest {
    private val network = NetworkHandover()
    private val addresses = setOf("192.0.2.3")

    @Test fun cableToWifiWithoutLossAndLateCableEvents() {
        network.available(1)
        assertEquals(Action.INITIAL, network.ready(1, "eth0", 2, addresses))
        network.available(2)
        assertEquals(Action.IGNORE, network.ready(1, "eth0", 2, addresses))
        assertEquals(Action.REFRESH, network.ready(2, "wlan0", 4, addresses))
        assertEquals(Action.IGNORE, network.lost(1))
        assertEquals(Action.IGNORE, network.ready(2, "wlan0", 4, addresses))
    }

    @Test fun delayedWifiInternetAndRepeatedValidation() {
        network.available(1)
        network.validation(1, true)
        network.ready(1, "eth0", 2, addresses)
        network.available(2)
        assertEquals(Action.IGNORE, network.validation(2, false))
        assertEquals(Action.REFRESH, network.ready(2, "wlan0", 4, addresses))
        assertEquals(Action.IGNORE, network.validation(1, true))
        assertEquals(Action.REFRESH, network.validation(2, true))
        assertEquals(Action.IGNORE, network.validation(2, true))
    }

    @Test fun internetReturnsWithoutAnInterfaceChange() {
        network.available(1)
        network.validation(1, true)
        network.ready(1, "wlan0", 4, addresses)
        assertEquals(Action.IGNORE, network.validation(1, false))
        assertEquals(Action.RESET, network.validation(1, true))
        assertEquals(Action.IGNORE, network.validation(1, true))
    }

    @Test fun wifiRoamingCanReuseTheSameInterfaceAndAddress() {
        network.available(1)
        network.ready(1, "wlan0", 4, addresses)
        network.available(2)
        assertEquals(Action.RESET, network.ready(2, "wlan0", 4, addresses))
        assertEquals(Action.IGNORE, network.ready(2, "wlan0", 4, addresses))
    }

    @Test fun recoveryAfterLossNotifiesPlaybackOnce() {
        network.available(1)
        network.ready(1, "wlan0", 4, addresses)
        assertEquals(Action.OFFLINE, network.lost(1))
        assertEquals(Action.IGNORE, network.lost(1))
        assertEquals(Action.IGNORE, network.ready(1, "wlan0", 4, addresses))
        network.available(3)
        assertEquals(Action.REFRESH, network.ready(3, "wlan0", 4, addresses))
        assertEquals(Action.IGNORE, network.ready(3, "wlan0", 4, addresses))
    }

    @Test fun incompleteLinksAndDuplicateEventsDoNotInterruptPlayback() {
        network.available(1)
        assertEquals(Action.IGNORE, network.ready(1, "", -1, emptySet()))
        assertEquals(Action.IGNORE, network.ready(1, "wlan0", 4, emptySet()))
        assertEquals(Action.INITIAL, network.ready(1, "wlan0", 4, addresses))
        network.available(1)
        assertEquals(Action.IGNORE, network.ready(1, "wlan0", 4, addresses))
        assertEquals(Action.RESET, network.ready(1, "wlan0", 4, setOf("192.0.2.4")))
    }
}
