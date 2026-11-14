package com.harvey.pcruntimeparaandroid.data.steam

import android.content.Context
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Steam original para Windows, nunca una reimplementación del login.
 *
 * El usuario obtiene SteamSetup.exe directamente de Valve. El asistente inicia
 * el instalador con el Wine existente; las credenciales y Steam Guard se manejan
 * exclusivamente dentro del cliente de Valve. No se guardan contraseñas.
 *
 * Esta clase NO promete compatibilidad de Steam/Wine ni descarga juegos por API.
 */
class SteamClientManager(
    private val context: Context,
    private val resolver: RuntimeResolver,
) {
    val installerFile: File get() = File(context.filesDir, "steam/SteamSetup.exe")

    /** Steam se instala normalmente en C:\\Program Files (x86)\\Steam. */
    fun installedClient(): File? {
        val driveC = File(resolver.prefixDir("steam"), "drive_c")
        val candidates = listOf(
            "Program Files (x86)/Steam",
            "Program Files/Steam",
            "Steam",
        )
        for (directory in candidates) {
            val dir = File(driveC, directory)
            for (name in listOf("steam.exe", "Steam.exe")) {
                File(dir, name).takeIf { it.isFile && it.length() > 0 }?.let { return it }
            }
        }
        return null
    }

    fun hasDownloadedInstaller(): Boolean = installerFile.let { it.isFile && looksLikeExe(it) }

    /**
     * Descargar solamente cuando el usuario lo solicite. El artefacto no se
     * empaqueta ni redistribuye con la app. Se verifica host HTTPS, respuesta,
     * tamaño limitado y cabecera PE (MZ), pero NO la firma Authenticode.
     */
    suspend fun downloadInstaller(
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        val target = installerFile
        target.parentFile?.mkdirs()
        val partial = File(target.parentFile, "SteamSetup.exe.part")
        var connection: HttpURLConnection? = null
        try {
            val url = URL(OFFICIAL_INSTALLER)
            require(url.protocol == "https" && valveCdn(url.host)) {
                "Origen de descarga no permitido"
            }
            val connected = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "AndroidPC/SteamInstaller")
            }
            connection = connected
            val response = connected.responseCode
            val resolved = connected.url
            require(resolved.protocol == "https" && valveCdn(resolved.host)) {
                "El instalador fue redirigido fuera del dominio oficial de Valve"
            }
            require(response == HttpURLConnection.HTTP_OK) {
                "Steam devolvió el código HTTP $response"
            }
            val total = connection.contentLengthLong
            require(total <= MAX_INSTALLER_SIZE) { "El instalador supera el tamaño permitido" }

            var downloaded = 0L
            var lastReported = 0L
            connected.inputStream.buffered().use { input ->
                partial.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val length = input.read(buffer)
                        if (length < 0) break
                        output.write(buffer, 0, length)
                        downloaded += length
                        require(downloaded <= MAX_INSTALLER_SIZE) {
                            "El instalador supera el tamaño permitido"
                        }
                        if (downloaded - lastReported >= 256 * 1024 || downloaded == total) {
                            lastReported = downloaded
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
            require(downloaded >= MIN_INSTALLER_SIZE && looksLikeExe(partial)) {
                "El archivo descargado no parece un instalador Windows válido"
            }
            Files.move(
                partial.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            onProgress(downloaded, total)
            target
        } finally {
            connection?.disconnect()
            partial.delete()
        }
    }

    private fun looksLikeExe(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < MIN_INSTALLER_SIZE) return@runCatching false
        file.inputStream().use { input ->
            input.read() == 'M'.code && input.read() == 'Z'.code
        }
    }.getOrDefault(false)

    private fun valveCdn(host: String): Boolean {
        val normalized = host.lowercase(java.util.Locale.ROOT)
        return normalized == "steamstatic.com" || normalized.endsWith(".steamstatic.com")
    }

    companion object {
        const val OFFICIAL_PAGE = "https://store.steampowered.com/about/"
        const val OFFICIAL_INSTALLER =
            "https://cdn.fastly.steamstatic.com/client/installer/SteamSetup.exe"
        private const val MAX_INSTALLER_SIZE = 128L * 1024 * 1024
        private const val MIN_INSTALLER_SIZE = 1024L
    }
}
