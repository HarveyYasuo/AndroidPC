package com.harvey.pcruntimeparaandroid.data.steamlite

import java.io.File
import java.nio.file.Files

/**
 * A conservative bridge between Steam Lite's *fresh* native verification and
 * AndroidPC's existing Room library / Wine launcher.
 *
 * Nothing here executes Windows code, copies content or trusts the historical
 * installation registry as proof of live integrity.
 */
internal object SteamLiteLibraryPolicy {
    fun isFresh(appId: Long, snapshot: SteamLiteInstallationState): Boolean =
        appId in 1..0xFFFF_FFFFL &&
            snapshot.appId == appId &&
            snapshot.phase in setOf("existing_verified", "assembled") &&
            snapshot.errorCode == null &&
            snapshot.selectedDepots in 1..12 &&
            snapshot.selectedDepots == snapshot.verifiedDepots &&
            snapshot.totalFiles > 0

    fun installationRoot(filesDir: File, appId: Long): File? {
        if (appId !in 1..0xFFFF_FFFFL) return null
        val base = File(filesDir, "steam-lite-installations")
        val appRoot = File(base, appId.toString())
        val install = File(appRoot, "public-windows")
        return runCatching {
            if (listOf(base, appRoot, install).any { Files.isSymbolicLink(it.toPath()) }) {
                return null
            }
            if (!install.isDirectory) return null
            val canonicalBase = filesDir.canonicalFile
            val canonicalInstall = install.canonicalFile
            if (!canonicalInstall.toPath().startsWith(canonicalBase.toPath())) return null
            canonicalInstall
        }.getOrNull()
    }

    fun safeExecutable(root: File, relativePath: String): File? {
        val normal = relativePath.replace('\\', '/')
        if (normal.isEmpty() || normal.length > 512 ||
            !normal.endsWith(".exe", ignoreCase = true)
        ) return null
        val segments = normal.split('/')
        if (segments.any { part ->
            part.isEmpty() || part == "." || part == ".." || ':' in part ||
                part.any { it.code < 32 || it.code == 127 }
        }) return null
        return runCatching {
            var cursor = root
            for (part in segments) {
                cursor = File(cursor, part)
                if (Files.isSymbolicLink(cursor.toPath())) return null
            }
            val file = cursor.canonicalFile
            if (!file.toPath().startsWith(root.canonicalFile.toPath())) return null
            if (!file.isFile) return null
            file
        }.getOrNull()
    }

    fun verifiedExecutables(
        filesDir: File,
        appId: Long,
        snapshot: SteamLiteInstallationState,
    ): List<File>? {
        if (!isFresh(appId, snapshot) || snapshot.executables.isEmpty()) return null
        val root = installationRoot(filesDir, appId) ?: return null
        val result = snapshot.executables.map { item ->
            safeExecutable(root, item.path) ?: return null
        }
        if (result.distinctBy { it.absolutePath }.size != result.size) return null
        return result
    }

    fun mayLaunch(
        filesDir: File,
        appId: Long,
        executable: File,
        snapshot: SteamLiteInstallationState,
    ): Boolean {
        val verified = verifiedExecutables(filesDir, appId, snapshot) ?: return false
        return runCatching {
            val wanted = executable.canonicalFile
            verified.any { it == wanted }
        }.getOrDefault(false)
    }

    /** The record selects which existing depots to check. PICS confirms their versions. */
    fun recordedDepotIds(record: SteamLiteInstalledRecord, current: SteamLiteDepotSnapshot): List<Long>? {
        if (current.phase != "ready" || current.truncated || current.appId != record.appId ||
            record.depots.size !in 1..12
        ) return null
        val ids = record.depots.map { it.depotId }
        if (ids.distinct().size != ids.size || ids.any { it !in 1..0xFFFF_FFFFL }) return null
        val manifestByDepot = current.depots.associate { it.depotId to it.manifestId }
        if (record.depots.any {
                (it.manifestId.toULongOrNull() ?: 0uL) == 0uL || manifestByDepot[it.depotId] != it.manifestId
            }
        ) return null
        return ids
    }

    /** Used only to prevent WineManager's sanitizer mutating Steam-managed files. */
    fun isManagedStorageFile(filesDir: File, file: File): Boolean =
        runCatching {
            val original = File(filesDir, "steam-lite-installations")
            if (Files.isSymbolicLink(original.toPath())) {
                false
            } else {
                val base = original.canonicalFile.toPath()
                base.startsWith(filesDir.canonicalFile.toPath()) &&
                    file.canonicalFile.toPath().startsWith(base)
            }
        }.getOrDefault(false)
}
