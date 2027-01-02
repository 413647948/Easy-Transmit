package io.easytransmit.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyMacTest {
    @Test
    fun recognisesTheSystemHotspot() {
        for (name in listOf("ap0", "swlan0", "softap0", "wlan1", "wlan2", "ap_br_wlan2", "vendorap0")) {
            assertEquals(name, true, classify(name, "192.168.43.1", 24, setOf("rmnet_data0"))?.shared)
        }
        assertEquals(true, classify("wlan0", "10.12.8.77", 24, emptySet())?.shared)
        assertEquals(true, classify("swlan0", "10.12.8.77", 24, null)?.shared)
    }

    @Test
    fun keepsJoinedWifiAndIgnoresOtherInterfaces() {
        assertEquals(false, classify("wlan0", "192.168.1.5", 24, setOf("wlan0"))?.shared)
        assertEquals(false, classify("wlan0", "192.168.1.5", 24, null)?.shared)
        for (name in listOf("rmnet_data1", "ccmni0", "v4-rmnet_data0", "tun0", "dummy0", "lo")) {
            assertNull(name, classify(name, "10.0.0.2", 24, emptySet()))
        }
        assertNull(classify("vendor0", "10.0.0.2", 24, setOf("vendor0")))
        assertNull(classify("vendor0", "10.0.0.2", 24, null))
        assertNull(classify("wlan0", "100.64.0.2", 24, emptySet()))
        assertNull(classify("wlan0", "192.168.1.5", 32, emptySet()))
    }

    @Test
    fun matchesAddressesInTheSubnet() {
        val network = LocalNetwork("172.20.10.1", 28, true)
        assertTrue(network.contains("172.20.10.14:7357"))
        assertFalse(network.contains("172.20.10.16:7357"))
        assertFalse(network.contains(""))
    }
}
