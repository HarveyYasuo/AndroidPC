package com.harvey.pcruntimeparaandroid.data.runtime

import android.net.Uri
import kotlinx.coroutines.Dispatchers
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
 * unverified .so. Import alone does not activate anything. An explicit
 * guest-side Vulkan probe is required before it can be selected by Wine.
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
        val driver: File,
    )

    fun stagedId(): String? = stagedRef.readTextOrNull()
        ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
    fun activeId(): String? = activeRef.readTextOrNull()
        ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
    fun staged(): Candidate? = candidate(stagedId())
    fun activated(): Candidate? = candidate(activeId())

    fun clearActivation() {
        activeRef.delete()
    }

    fun activate(candidate: Candidate) {
        val verified = this.candidate(candidate.sha256)
        require(verified?.driver?.canonicalPath == candidate.driver.canonicalPath) {
            "El controlador importado cambió; vuelve a importarlo."
        }
        root.mkdirs()
        activeRef.writeText(candidate.sha256)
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
            require(isAarch64GlibcElf(temp)) {
                "El controlador no es ELF ARM64 glibc. " +
                    "Un paquete Android Bionic/AdrenoTools no funciona directamente en PRoot."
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
                    JSONObject().put("library_path", soGuest).put("api_version", "1.3.0"),
                ).toString(),
            )
            File(dir, "sha256.txt").writeText(hash)
            // Import never activates the driver. A previously activated driver
            // stays unchanged; explicit test must authorize the new candidate.
            stagedRef.writeText(hash)
            Candidate(hash, manifestGuest, dest)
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
            !runCatching { sha256(file) == id }.getOrDefault(false)
        ) return null
        return Candidate(
            id,
            "/engines/androidpc-panvk/${id.take(16)}/panvk_icd.aarch64.json",
            file,
        )
    }

    private fun File.readTextOrNull(): String? =
        runCatching { readText().trim() }.getOrNull()

    companion object {
        private const val MAX_SO_SIZE = 100L * 1024L * 1024L

        private fun copyLimited(input: java.io.InputStream, out: java.io.OutputStream) {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= MAX_SO_SIZE) { "Controlador demasiado grande." }
                out.write(buffer, 0, n)
            }
        }

        /** Necessary conditions, NOT proof the ICD is safe or compatible. */
        fun isAarch64GlibcElf(file: File): Boolean {
            if (!file.isFile || file.length() < 1024 ||
                file.length() > MAX_SO_SIZE
            ) return false
            val header = FileInputStream(file).use { input ->
                ByteArray(20).also {
                    if (input.read(it) != 20) return false
                }
            }
            if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
                header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte() ||
                header[4] != 2.toByte() || header[5] != 1.toByte() ||
                header[16] != 3.toByte() || header[17] != 0.toByte() ||
                header[18] != 183.toByte() || header[19] != 0.toByte()
            ) return false
            val needle = "libc.so.6".toByteArray(Charsets.US_ASCII)
            val buffer = ByteArray(8192)
            var overlap = ByteArray(0)
            FileInputStream(file).use { stream ->
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    val chunk = overlap + buffer.copyOf(n)
                    if (containsBytes(chunk, needle)) return true
                    overlap = chunk.takeLast(needle.size - 1).toByteArray()
                }
            }
            return false
        }

        private fun containsBytes(input: ByteArray, search: ByteArray): Boolean {
            if (input.size < search.size) return false
            for (start in 0..(input.size - search.size)) {
                var same = true
                for (i in search.indices) {
                    if (input[start + i] != search[i]) {
                        same = false
                        break
                    }
                }
                if (same) return true
            }
            return false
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
