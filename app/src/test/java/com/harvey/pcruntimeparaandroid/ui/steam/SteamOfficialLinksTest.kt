package com.harvey.pcruntimeparaandroid.ui.steam

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Prevent credentials from accidentally entering any user-facing legal URL. */
class SteamOfficialLinksTest {
    @Test
    fun linksAreHttpsValveHostsWithNoAccountParameters() {
        val expectedHosts = mapOf(
            SteamOfficialLinks.SUBSCRIBER_AGREEMENT to "store.steampowered.com",
            SteamOfficialLinks.VALVE_PRIVACY to "store.steampowered.com",
            SteamOfficialLinks.STEAM_GUARD_SUPPORT to "help.steampowered.com",
        )
        assertEquals(3, expectedHosts.size)
        expectedHosts.forEach { (url, hostname) ->
            val parsed = URI(url)
            assertEquals("https", parsed.scheme)
            assertEquals(hostname, parsed.host)
            assertEquals(null, parsed.rawUserInfo)
            assertEquals(null, parsed.rawQuery)
            assertEquals(null, parsed.rawFragment)
            assertFalse(parsed.path.isNullOrBlank())
        }
    }
}
