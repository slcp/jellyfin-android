package org.jellyfin.mobile.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WifiEndpointSelectorTest {
    @Test
    fun selectsLocalOnlyForExactKnownSsid() {
        val primary = "https://jellyfin.example.org"
        val local = "https://jellyfin.lan/base"
        assertEquals(local, selectEndpoint(primary, local, "Home", "Home"))
        assertEquals(primary, selectEndpoint(primary, local, "Home", "home"))
        assertEquals(primary, selectEndpoint(primary, local, "Home", null))
        assertEquals(primary, selectEndpoint(primary, local, null, null))
        assertEquals(primary, selectEndpoint(primary, null, "Home", "Home"))
    }

    @Test
    fun normalizesAndroidSsidWithoutRemovingSignificantSpaces() {
        assertEquals(" Home ", normalizeSsid("\" Home \""))
        assertNull(normalizeSsid("<unknown ssid>"))
        assertNull(normalizeSsid("\"\""))
    }
}
