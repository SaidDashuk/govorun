package ru.govorun.intercom

import org.junit.Assert.*
import org.junit.Test

class LocalNetworkAccessTest {
    @Test fun android17WaitsForAnExplicitLocalNetworkGrant() {
        for(api in listOf(37,38)){
            assertEquals("android.permission.ACCESS_LOCAL_NETWORK",localNetworkPermission(api))
            assertFalse(mayOpenLan(api,false))
            assertTrue(mayOpenLan(api,true))
        }
    }
    @Test fun olderAndroidCanDiscoverBeforeRequestingNearbyDevices() {
        assertEquals("android.permission.NEARBY_WIFI_DEVICES",localNetworkPermission(36))
        assertNull(localNetworkPermission(35))
        assertTrue(mayOpenLan(36,false))
        assertTrue(mayOpenLan(28,false))
    }
}
