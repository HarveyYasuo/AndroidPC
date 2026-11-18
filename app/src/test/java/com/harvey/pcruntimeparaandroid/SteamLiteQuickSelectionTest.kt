package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDepot
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDepotSnapshot
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteDepotSuggestion
import com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteQuickSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SteamLiteQuickSelectionTest {
    private val windows = SteamLiteDepot(
        depotId = 1234,
        name = "Windows content",
        manifestId = "987654321",
        installedSizeBytes = 1024,
        downloadSizeBytes = 1024,
        osList = listOf("windows"),
        architecture = "64",
        language = null,
        shared = false,
    )
    private fun ready() = SteamLiteDepotSnapshot(
        phase = "ready", appId = 8765, branch = "public",
        depots = listOf(windows), truncated = false,
    )
    private fun proposal() = SteamLiteDepotSuggestion(
        status = "proposed", appId = 8765,
        target = "windows-x64", language = "spanish",
        candidateDepotIds = listOf(1234),
    )

    @Test fun acceptsKnownWindowsManifestOnly() {
        val choice = SteamLiteQuickSelection.from(ready(), proposal())
        assertEquals(listOf(1234L), choice?.depotIds)
    }

    @Test fun rejectsTruncatedSnapshot() {
        assertNull(SteamLiteQuickSelection.from(ready().copy(truncated = true), proposal()))
    }

    @Test fun rejectsUnknownOrStaleDepot() {
        assertNull(
            SteamLiteQuickSelection.from(
                ready(), proposal().copy(candidateDepotIds = listOf(999L)),
            ),
        )
        assertNull(SteamLiteQuickSelection.from(ready(), proposal().copy(appId = 999)))
    }

    @Test fun rejectsNonWindowsOrUnknownManifest() {
        assertNull(
            SteamLiteQuickSelection.from(
                ready().copy(depots = listOf(windows.copy(osList = listOf("linux")))),
                proposal(),
            ),
        )
        assertNull(
            SteamLiteQuickSelection.from(
                ready().copy(depots = listOf(windows.copy(manifestId = ""))),
                proposal(),
            ),
        )
    }

    @Test fun rejectsUnapprovedOrExcessiveSelection() {
        assertNull(SteamLiteQuickSelection.from(ready(), proposal().copy(status = "error")))
        assertNull(
            SteamLiteQuickSelection.from(
                ready(), proposal().copy(candidateDepotIds = List(13) { 1234L }),
            ),
        )
    }
}
