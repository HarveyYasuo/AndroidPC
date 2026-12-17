package com.harvey.pcruntimeparaandroid.data.runtime

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * Keeps imported PanVK separate from the pinned controller in the APK.
 * Only the pinned bundle is eligible for automatic use.
 */
internal class PanvkDriverSandbox(
    private val resolver: RuntimeResolver,
    private val bundled: Boolean = false,
) {
    private val directoryName get() = if (bundled) "androidpc-panvk-system" else "androidpc-panvk"
    private val root get() = File(resolver.enginesHost, directoryName)
    private val stagedRef get() = File(root, "staged.sha")
    private val activeRef get() = File(root, "active.sha")

    data class Candidate(
        val sha256: String,
        val manifest: String,
        val guestDependencyDir: String?,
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
        val source = resolver.context.contentResolver.openInputStream(uri)
            ?: error("No se pudo abrir el archivo del controlador.")
        source.use { install(it) }
    }

    suspend fun bundledCandidate(): Candidate = withContext(Dispatchers.IO) {
        check(bundled)
        bundledInstall.withLock {
            candidate(BUNDLED_HASH) ?: resolver.context.assets.open(BUNDLED_ASSET).use {
                install(it, expectedHash = BUNDLED_HASH)
                checkNotNull(candidate(BUNDLED_HASH)) { "No se pudo confirmar la copia instalada de PanVK." }
            }
        }
    }

    /**
     * Comprobación rápida solo para arranques calientes ya cacheados: exige
     * manifiesto, driver y deps/ presentes, pero NO re-hashea los 33.9 MB.
     */
    internal fun existingBundledCandidateFast(): Candidate? {
        if (!bundled) return null
        val id = BUNDLED_HASH
        val dir = File(root, id.take(16))
        val file = File(dir, "libvulkan_panfrost.so")
        val manifest = File(dir, "panvk_icd.aarch64.json")
        val depsDir = File(dir, "deps")
        if (!file.isFile || file.length() == 0L || !manifest.isFile || !depsDir.isDirectory) return null
        if (!ALLOWED_DEPENDENCIES.all { File(depsDir, it).isFile }) return null
        val guestDir = "/engines/$directoryName/${id.take(16)}"
        val icd = runCatching {
            if (manifest.length() !in 1L..4096L) return null
            JSONObject(manifest.readText()).getJSONObject("ICD")
        }.getOrNull() ?: return null
        if (icd.optString("library_path") != "$guestDir/libvulkan_panfrost.so" ||
            icd.optString("api_version") !in setOf("1.1.0", "1.3.0")
        ) return null
        return Candidate(id, "$guestDir/panvk_icd.aarch64.json", "$guestDir/deps")
    }

    private suspend fun install(source: java.io.InputStream, expectedHash: String? = null): Candidate {
        root.mkdirs()
        val temp = File.createTempFile(".panvk-staging-", ".so", resolver.context.cacheDir)
        val dependencies = mutableMapOf<String, File>()
        return try {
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
                            val fileName = name.substringAfterLast('/')
                            if (!entry.isDirectory && fileName in ALLOWED_DEPENDENCIES) {
                                require(fileName !in dependencies) { "Dependencia repetida: $fileName" }
                                val dependencyTemp = File.createTempFile(
                                    ".panvk-dependency-", ".so", resolver.context.cacheDir,
                                )
                                dependencies[fileName] = dependencyTemp
                                FileOutputStream(dependencyTemp).use { dest ->
                                    copyLimited(zip, dest, MAX_DEPENDENCY_SIZE)
                                }
                                require(dependencyTemp.length() > 0) { "Dependencia vacía: $fileName" }
                            } else if (!entry.isDirectory &&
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
            val driverDeps = requireNotNull(PanvkElf.neededLibraries(temp)) {
                "Se requiere una biblioteca ELF ARM64 con dependencia glibc, " +
                    "sin RPATH/RUNPATH ni bibliotecas Android Bionic."
            }
            require(validDependencies(dependencies, driverDeps)) {
                "El paquete trae una dependencia incompatible con el controlador."
            }
            val hash = bundleId(temp, dependencies)
            require(expectedHash == null || hash == expectedHash) { "La huella del paquete PanVK no coincide." }
            val dir = File(root, hash.take(16))
            dir.mkdirs()
            val dest = File(dir, "libvulkan_panfrost.so")
            if (!dest.isFile || sha256(dest) != sha256(temp)) {
                FileInputStream(temp).use { src ->
                    FileOutputStream(dest).use { dst -> src.copyTo(dst) }
                }
            }
            val dependencyDir = if (dependencies.isNotEmpty()) {
                val localDir = File(dir, "deps").apply { mkdirs() }
                dependencies.forEach { (name, file) ->
                    file.copyTo(File(localDir, name), overwrite = true)
                }
                "/engines/$directoryName/${hash.take(16)}/deps"
            } else null
            val manifestHost = File(dir, "panvk_icd.aarch64.json")
            val manifestGuest = "/engines/$directoryName/${hash.take(16)}/panvk_icd.aarch64.json"
            val soGuest = "/engines/$directoryName/${hash.take(16)}/libvulkan_panfrost.so"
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
            if (!bundled) stagedRef.writeText(hash)
            Candidate(hash, manifestGuest, dependencyDir)
        } finally {
            temp.delete()
            dependencies.values.forEach { it.delete() }
        }
    }

    private fun candidate(id: String?): Candidate? {
        if (id == null || !id.matches(Regex("[0-9a-f]{64}"))) return null
        val dir = File(root, id.take(16))
        val file = File(dir, "libvulkan_panfrost.so")
        val manifest = File(dir, "panvk_icd.aarch64.json")
        val dependencies = File(dir, "deps").listFiles().orEmpty().associateBy { it.name }
        val needed = PanvkElf.neededLibraries(file) ?: return null
        if (!validDependencies(dependencies, needed)) return null
        if (!file.isFile || !manifest.isFile ||
            !runCatching { bundleId(file, dependencies) == id }.getOrDefault(false)
        ) return null
        val guestDir = "/engines/$directoryName/${id.take(16)}"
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
            if (dependencies.isNotEmpty()) "$guestDir/deps" else null,
        )
    }

    private fun File.readTextOrNull(): String? =
        runCatching { if (length() in 64L..66L) readText().trim() else null }.getOrNull()

    companion object {
        private const val BUNDLED_ASSET = "panvk-a50.zip"
        internal const val BUNDLED_HASH = "703c61c88a030139201220774ca5d8620d00bb979d343f90b312759073f86c4f"
        private val bundledInstall = Mutex()

        internal fun supportsDefaultDevice(
            model: String,
            board: String,
            hardware: String,
            sdk: Int,
            kernelRelease: String,
            kernelVersion: String,
        ): Boolean {
            val validatedA50Custom = model == "SM-A505F" && board == "exynos9611" &&
                hardware == "exynos9610" && sdk == 34 &&
                kernelRelease == "4.14.194 - Mint Beta 1413" &&
                kernelVersion == "#1 SMP PREEMPT Wed Jul 30 03:56:26 PST 2025"
            // Solo el SM-A505G stock validado en frío en Fase 1; el resto de Mali
            // sigue sin habilitar PanVK automáticamente.
            val validatedA505GStock = model == "SM-A505G" && board == "exynos9610" &&
                hardware == "exynos9610" && sdk == 30 &&
                kernelRelease == "4.14.113-24323734" &&
                kernelVersion == "#1 SMP PREEMPT Wed Mar 1 07:36:21 KST 2023"
            return validatedA50Custom || validatedA505GStock
        }
        private val ALLOWED_DEPENDENCIES = setOf(
            "libSPIRV-Tools.so", "libwayland-client.so.0",
            "libxcb-dri3.so.0", "libxcb-present.so.0",
        )
        private const val MAX_DEPENDENCY_SIZE = 16L * 1024 * 1024

        private suspend fun copyLimited(
            input: java.io.InputStream,
            out: java.io.OutputStream,
            limit: Long = PanvkElf.MAX_SIZE,
        ) {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= limit) { "Archivo del controlador demasiado grande." }
                out.write(buffer, 0, n)
            }
        }

        private fun validDependencies(dependencies: Map<String, File>, needed: List<String>): Boolean =
            dependencies.all { (name, file) ->
                name in ALLOWED_DEPENDENCIES && name in needed &&
                    file.length() in 1L..MAX_DEPENDENCY_SIZE && PanvkElf.neededLibraries(file) != null
            }

        private fun bundleId(driver: File, dependencies: Map<String, File>): String {
            val driverHash = sha256(driver)
            if (dependencies.isEmpty()) return driverHash
            val hashes = dependencies.toSortedMap().entries.joinToString(":") { (name, file) ->
                "$name=${sha256(file)}"
            }
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest("$driverHash:$hashes".toByteArray())
                .joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }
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
