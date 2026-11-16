package com.harvey.pcruntimeparaandroid.ui

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidPcLegalLinksTest {
    @Test
    fun websiteLegalUrlsAreOfficialSiteHttpsWithoutPersonalData() {
        listOf(
            AndroidPcLegalLinks.PRIVACY,
            AndroidPcLegalLinks.TERMS,
            AndroidPcLegalLinks.DATA_DELETION,
            AndroidPcLegalLinks.STEAM_DISCLOSURE,
        ).forEach { link ->
            val uri = URI(link)
            assertEquals("https", uri.scheme)
            assertEquals("harveyyasuo.github.io", uri.host)
            assertNull(uri.rawQuery)
            assertNull(uri.rawFragment)
            assertNull(uri.userInfo)
        }
    }
}
