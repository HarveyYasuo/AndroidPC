package com.harvey.pcruntimeparaandroid.data.runtime

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Opt-in staging of a user-provided glibc AArch64 PanVK ICD.
 *
 * Never installs a Bionic Android driver in Ubuntu and never loads an
 * unverified .so. The isolated probe never enables a driver for Wine.
 * Third-party GPU drivers may trigger kernel faults: user confirmation in UI
 * is mandatory before the first device probe.
 */
internal class PanvkDriverSandbox(private val resolver: RuntimeResolver) {
    private val root get() = File(resolver.enginesHost, "androidpc-panvk")
    private val stagedRef get() = File(root, "staged.sha")
    private val activeRef get() = File(root, "active.sha")

    data class Candidate(
        val sha256: String,
        val manifest: String,
    )

    fun stagedId(): String? = stagedRef.readTextOrNull()
        ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
    fun activeId(): String? = activeRef.readTextOrNull()
        ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
    fun staged(): Candidate? = candidate(stagedId())

    fun clearActivation() {
        activeRef.delete()
    }

    suspend fun importFrom(uri: Uri): Candidate = withContext(Dispatchers.IO) {
        root.mkdirs()
        val temp = File.createTempFile(".panvk-staging-", ".so", resolver.context.cacheDir)
        try {
            val source = resolver.context.contentResolver.openInputStream(uri)
                ?: error("No se pudo abrir el archivo del controlador.")
            source.use { input ->
                val buffered = BufferedInputStream(input)
                buffered.mark(4)
                val magic = ByteArray(4)
                val read = buffered.read(magic)
                buffered.reset()
                if (read == 4 && magic[0] == 'P'.code.toByte() &&
                    magic[1] == 'K'.code.toByte()
                ) {
                    ZipInputStream(buffered).use { zip ->
                        var selected = false
                        var count = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val entry = zip.nextEntry ?: break
                            count++
                            require(count <= 24) { "El ZIP tiene demasiadas entradas." }
                            val name = entry.name
                            require(!name.contains("..") && !name.startsWith("/") &&
                                !name.contains('\\')) { "Ruta ZIP no permitida." }
                            if (!entry.isDirectory &&
                                name.substringAfterLast('/').contains("panfrost", true) &&
                                name.endsWith(".so", true)
                            ) {
                                require(!selected) { "Solo se admite una biblioteca PanVK." }
                                FileOutputStream(temp).use { dest -> copyLimited(zip, dest) }
                                selected = true
                            } else {
                                // Metadata/license entries are never extracted.
                                var total = 0L
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val n = zip.read(buffer)
                                    if (n <= 0) break
                                    total += n
                                    require(total <= 64 * 1024) {
                                        "ZIP con contenido adicional demasiado grande."
                                    }
                                }
                            }
                            zip.closeEntry()
                        }
                        require(selected) { "No hay una biblioteca PanVK en el ZIP." }
                    }
                } else {
                    FileOutputStream(temp).use { dest -> copyLimited(buffered, dest) }
                }
            }
            require(PanvkElf.neededLibraries(temp) != null) {
                "Se requiere una biblioteca ELF ARM64 con dependencia glibc, " +
                    "sin RPATH/RUNPATH ni bibliotecas Android Bionic."
            }
            val hash = sha256(temp)
            val dir = File(root, hash.take(16))
            dir.mkdirs()
            val dest = File(dir, "libvulkan_panfrost.so")
            if (!dest.isFile || sha256(dest) != hash) {
                FileInputStream(temp).use { src ->
                    FileOutputStream(dest).use { dst -> src.copyTo(dst) }
                }
            }
            val manifestHost = File(dir, "panvk_icd.aarch64.json")
            val manifestGuest = "/engines/androidpc-panvk/${hash.take(16)}/panvk_icd.aarch64.json"
            val soGuest = "/engines/androidpc-panvk/${hash.take(16)}/libvulkan_panfrost.so"
            manifestHost.writeText(
                JSONObject().put("file_format_version", "1.0.0").put(
                    "ICD",
                    // Let the loader query the real driver version at probe time.
                    JSONObject().put("library_path", soGuest).put("api_version", "1.1.0"),
                ).toString(),
            )
            File(dir, "sha256.txt").writeText(hash)
            // Import only changes the reference used by the manual probe.
            currentCoroutineContext().ensureActive()
            stagedRef.writeText(hash)
            Candidate(hash, manifestGuest)
        } finally {
            temp.delete()
        }
    }

    private fun candidate(id: String?): Candidate? {
        if (id == null || !id.matches(Regex("[0-9a-f]{64}"))) return null
        val dir = File(root, id.take(16))
        val file = File(dir, "libvulkan_panfrost.so")
        val manifest = File(dir, "panvk_icd.aarch64.json")
        if (!file.isFile || !manifest.isFile ||
            !runCatching { sha256(file) == id }.getOrDefault(false) ||
            PanvkElf.neededLibraries(file) == null
        ) return null
        val guestDir = "/engines/androidpc-panvk/${id.take(16)}"
        val icd = runCatching {
            if (manifest.length() !in 1L..4096L) return null
            JSONObject(manifest.readText()).getJSONObject("ICD")
        }.getOrNull() ?: return null
        if (icd.optString("library_path") != "$guestDir/libvulkan_panfrost.so" ||
            icd.optString("api_version") !in setOf("1.1.0", "1.3.0")
        ) return null
        return Candidate(
            id,
            "$guestDir/panvk_icd.aarch64.json",
        )
    }

    private fun File.readTextOrNull(): String? =
        runCatching { if (length() in 64L..66L) readText().trim() else null }.getOrNull()

    companion object {
        private suspend fun copyLimited(input: java.io.InputStream, out: java.io.OutputStream) {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= PanvkElf.MAX_SIZE) { "Controlador demasiado grande." }
                out.write(buffer, 0, n)
            }
        }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") {
                String.format(Locale.US, "%02x", it.toInt() and 0xff)
            }
        }
    }
}
