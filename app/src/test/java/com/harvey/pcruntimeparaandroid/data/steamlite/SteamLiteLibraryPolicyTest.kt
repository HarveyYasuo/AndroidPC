package com.harvey.pcruntimeparaandroid.data.steamlite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SteamLiteLibraryPolicyTest {
    private fun verified(appId: Long, vararg paths: String) = SteamLiteInstallationState(
        phase = "existing_verified",
        appId = appId,
        selectedDepots = 2,
        verifiedDepots = 2,
        totalFiles = 12,
        executableCount = paths.size,
        executables = paths.map { SteamLitePeExecutable(it, "x86_64", "pe32_plus") },
    )

    @Test
    fun refusesHistoricalUnverifiedAndMismatchedApp() {
        val snapshot = verified(42, "game.exe")
        assertTrue(SteamLiteLibraryPolicy.isFresh(42, snapshot))
        assertFalse(SteamLiteLibraryPolicy.isFresh(43, snapshot))
        assertFalse(SteamLiteLibraryPolicy.isFresh(42, snapshot.copy(phase = "planned")))
        assertFalse(SteamLiteLibraryPolicy.isFresh(42, snapshot.copy(verifiedDepots = 1)))
        assertFalse(SteamLiteLibraryPolicy.isFresh(42, snapshot.copy(errorCode = "BAD")))
        assertFalse(SteamLiteLibraryPolicy.isFresh(42, snapshot.copy(totalFiles = 0)))
    }

    @Test
    fun reusesActualVerifiedExeWithNoCopyAndRejectsTraversal() {
        val tmp = Files.createTempDirectory("steam-lite-policy").toFile()
        try {
            val root = File(tmp, "steam-lite-installations/42/public-windows")
            assertTrue(root.mkdirs())
            val game = File(root, "game.exe")
            game.writeBytes(byteArrayOf(0x4d, 0x5a))
            val snapshot = verified(42, "game.exe")
            val result = SteamLiteLibraryPolicy.verifiedExecutables(tmp, 42, snapshot)
            assertNotNull(result)
            assertEquals(listOf(game.canonicalFile), result)
            assertTrue(SteamLiteLibraryPolicy.mayLaunch(tmp, 42, game, snapshot))
            assertFalse(SteamLiteLibraryPolicy.mayLaunch(tmp, 43, game, snapshot))
            assertFalse(SteamLiteLibraryPolicy.mayLaunch(
                tmp, 42, game, snapshot.copy(phase = "idle")
            ))
            for (unsafe in listOf("../escape.exe", "/absolute.exe", "a/../game.exe",
                "C:\\game.exe", "game.exe/child.exe", "./game.exe")) {
                assertNull(SteamLiteLibraryPolicy.safeExecutable(root, unsafe))
            }
            val unrelated = File(tmp, "not-steam.exe").apply { writeText("test") }
            assertFalse(SteamLiteLibraryPolicy.isManagedStorageFile(tmp, unrelated))
            assertTrue(SteamLiteLibraryPolicy.isManagedStorageFile(tmp, game))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun rejectsSymlinksIncludingIntermediateDirectories() {
        val tmp = Files.createTempDirectory("steam-lite-link").toFile()
        try {
            val root = File(tmp, "steam-lite-installations/42/public-windows")
            assertTrue(root.mkdirs())
            val outside = File(tmp, "outside.exe").apply { writeText("not in library") }
            val link = File(root, "linked.exe")
            val linked = runCatching {
                Files.createSymbolicLink(link.toPath(), outside.toPath())
            }.isSuccess
            if (linked) {
                assertNull(SteamLiteLibraryPolicy.safeExecutable(root, "linked.exe"))
                assertNull(SteamLiteLibraryPolicy.verifiedExecutables(
                    tmp, 42, verified(42, "linked.exe")
                ))
            }
            val real = File(root, "real")
            assertTrue(real.mkdirs())
            File(real, "valid.exe").writeText("game")
            val alias = File(root, "alias")
            if (runCatching { Files.createSymbolicLink(alias.toPath(), real.toPath()) }.isSuccess) {
                assertNull(SteamLiteLibraryPolicy.safeExecutable(root, "alias/valid.exe"))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }
}
