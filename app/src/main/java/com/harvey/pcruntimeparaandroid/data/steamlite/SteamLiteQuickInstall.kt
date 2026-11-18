package com.harvey.pcruntimeparaandroid.data.steamlite

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * One guided, user-approved installation over existing native operations.
 *
 * No bypass of authentication, PICS manifest leases, CDN ownership checks,
 * SHA-1 verification, native storage reserves or installation receipts.
 * Depot suggestions are only metadata filters; they require user review.
 */
data class SteamLiteQuickSelection(
    val appId: Long,
    val language: String,
    val depots: List<SteamLiteDepot>,
) {
    val depotIds: List<Long> get() = depots.map { it.depotId }

    companion object {
        fun from(
            snapshot: SteamLiteDepotSnapshot,
            suggestion: SteamLiteDepotSuggestion,
        ): SteamLiteQuickSelection? {
            if (snapshot.phase != "ready" || snapshot.truncated ||
                snapshot.appId == 0L || suggestion.appId != snapshot.appId ||
                suggestion.status != "proposed" ||
                suggestion.target != "windows-x64" ||
                suggestion.language !in setOf("spanish", "english") ||
                suggestion.candidateDepotIds.isEmpty() ||
                suggestion.candidateDepotIds.size > 12 ||
                suggestion.candidateDepotIds.distinct().size != suggestion.candidateDepotIds.size
            ) return null
            val known = snapshot.depots.associateBy { it.depotId }
            val chosen = suggestion.candidateDepotIds.map { known[it] ?: return null }
            // Metadata proposals are not dependency resolution. Reject clearly
            // non-Windows or missing-manifest candidates, never guess replacements.
            if (chosen.any { depot ->
                    depot.manifestId.isBlank() ||
                        (depot.osList.isNotEmpty() && depot.osList.none { os ->
                            os.equals("windows", ignoreCase = true) ||
                                os.equals("win", ignoreCase = true)
                        })
                }
            ) return null
            return SteamLiteQuickSelection(
                appId = snapshot.appId,
                language = suggestion.language,
                depots = chosen,
            )
        }
    }
}

object SteamLiteQuickInstall {
    private const val POLL_MS = 650L
    private const val PREPARE_TIMEOUT_MS = 120_000L
    private const val DEPOT_TIMEOUT_MS = 21_600_000L // 6 hours, per depot
    private const val ASSEMBLY_TIMEOUT_MS = 1_800_000L // 30 minutes

    private fun fail(stage: String, code: String?): Nothing {
        throw IllegalStateException("$stage: ${code ?: "UNKNOWN"}")
    }

    /**
     * Read-only preparation: preflight, PICS discovery and Windows x64/locale
     * filtering. Nothing is downloaded. The returned proposal MUST be confirmed
     * by the user before execute() is called.
     */
    suspend fun prepare(
        context: Context,
        appId: Long,
        language: String,
        progress: (String) -> Unit,
    ): SteamLiteQuickSelection {
        require(appId > 0L && language in setOf("es", "en"))
        progress("Comprobando almacenamiento y sesión…")
        val preflight = withContext(Dispatchers.IO) {
            SteamLiteEngine.downloadPreflight(appId, context.filesDir.usableSpace)
        }
        if (preflight.appId != appId ||
            preflight.status != "depot_discovery_pending"
        ) fail("Comprobación inicial", preflight.errorCode)

        progress("Consultando los archivos Windows de este juego…")
        // Reuse a current same-app PICS snapshot; changing generations during
        // an existing authorized operation would invalidate native leases.
        val current = withContext(Dispatchers.IO) { SteamLiteEngine.depotSnapshot() }
        val snapshot = if (current.phase == "ready" && current.appId == appId &&
            !current.truncated
        ) current else {
            val started = withContext(Dispatchers.IO) {
                SteamLiteEngine.startDepotDiscovery(context, appId)
            }
            if (!started) fail("Consulta de componentes", "PICS_NOT_STARTED")
            waitForDepotList(appId)
        }

        progress("Preparando una selección para revisar…")
        val proposal = withContext(Dispatchers.IO) {
            SteamLiteEngine.depotRecommendation(appId, language)
        }
        return SteamLiteQuickSelection.from(snapshot, proposal)
            ?: fail("Selección no verificable", proposal.status)
    }

    /**
     * Called only after explicit user approval of the proposed depot IDs.
     * Each depot gets its own manifest-checked native plan, then download,
     * followed by an independently planned and verified multi-depot assembly.
     */
    suspend fun execute(
        context: Context,
        choice: SteamLiteQuickSelection,
        progress: (String) -> Unit,
    ): SteamLiteInstallationState {
        val appId = choice.appId
        val current = withContext(Dispatchers.IO) { SteamLiteEngine.depotSnapshot() }
        if (SteamLiteQuickSelection.from(
                current,
                SteamLiteDepotSuggestion(
                    status = "proposed",
                    appId = appId,
                    target = "windows-x64",
                    language = choice.language,
                    candidateDepotIds = choice.depotIds,
                ),
            )?.depots != choice.depots
        ) fail("La consulta del juego cambió", "REFRESH_REQUIRED")

        for ((index, depotId) in choice.depotIds.withIndex()) {
            val prefix = "Componente ${index + 1}/${choice.depotIds.size}"
            progress("$prefix: verificando archivos existentes…")
            startWithShortRetry {
                SteamLiteEngine.depotManagerBegin(context, appId, depotId, execute = false)
            }
            waitForDepot(appId, depotId, "depot_plan", "planned", PREPARE_TIMEOUT_MS)

            progress("$prefix: descargando y verificando contenido autorizado…")
            startWithShortRetry {
                SteamLiteEngine.depotManagerBegin(context, appId, depotId, execute = true)
            }
            waitForDepot(
                appId, depotId, "depot_download", "depot_files_complete", DEPOT_TIMEOUT_MS,
            ) { snapshot ->
                val total = snapshot.depotTotalBytes
                if (total > 0L) {
                    val current = (
                        snapshot.depotExistingBytes + snapshot.depotDownloadedBytes +
                            snapshot.verifiedBytes
                    ).coerceAtMost(total)
                    val percent = (current * 100L / total).toInt()
                    progress("$prefix: $percent% de archivos verificados/transferidos")
                }
            }
        }

        progress("Comprobando recibos y preparando instalación…")
        val ids = choice.depotIds
        startWithShortRetry {
            SteamLiteEngine.installationBegin(context, appId, ids, execute = false)
        }
        awaitInstallation(appId, "planned", ASSEMBLY_TIMEOUT_MS)

        progress("Ensamblando el juego verificado en AndroidPC…")
        startWithShortRetry {
            SteamLiteEngine.installationBegin(context, appId, ids, execute = true)
        }
        return awaitInstallation(appId, "assembled", ASSEMBLY_TIMEOUT_MS) { snapshot ->
            if (snapshot.bytesTotal > 0) {
                val completed = (snapshot.bytesCopied + snapshot.bytesReused)
                    .coerceAtMost(snapshot.bytesTotal)
                progress("Ensamblando: ${completed * 100 / snapshot.bytesTotal}%")
            }
        }
    }

    /** Cancels an in-flight quick install; native verified files are retained. */
    fun stop() {
        SteamLiteEngine.cancelDepotDiscovery()
        SteamLiteEngine.pauseDepotManager()
        SteamLiteEngine.installationCancel()
    }

    private suspend fun startWithShortRetry(start: () -> Boolean) {
        // Rust publishes "planned" just before its worker finishes. Wait for
        // that worker to exit instead of failing when an adjacent step races it.
        repeat(20) {
            currentCoroutineContext().ensureActive()
            if (withContext(Dispatchers.IO) { start() }) return
            delay(300)
        }
        fail("El plan ya no está autorizado o cambió", "REPLAN_REQUIRED")
    }

    private suspend fun waitForDepotList(appId: Long): SteamLiteDepotSnapshot {
        val deadline = SystemClock.elapsedRealtime() + PREPARE_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            currentCoroutineContext().ensureActive()
            val snap = withContext(Dispatchers.IO) { SteamLiteEngine.depotSnapshot() }
            if (snap.appId == appId) {
                if (snap.phase == "ready" && !snap.truncated) return snap
                if (snap.phase == "ready" && snap.truncated) fail("PICS incompleto", "TRUNCATED")
                if (snap.phase == "error") fail("Consulta de componentes", snap.errorCode)
            }
            delay(POLL_MS)
        }
        fail("Consulta de componentes", "TIMEOUT")
    }

    private suspend fun waitForDepot(
        appId: Long,
        depotId: Long,
        mode: String,
        done: String,
        timeoutMs: Long,
        onProgress: (SteamLiteCdnPilotState) -> Unit = {},
    ): SteamLiteCdnPilotState {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            currentCoroutineContext().ensureActive()
            val snap = withContext(Dispatchers.IO) { SteamLiteEngine.cdnPilotSnapshot() }
            if (snap.appId == appId && snap.depotId == depotId && snap.mode == mode) {
                onProgress(snap)
                if (snap.phase == done) return snap
                if (snap.phase in setOf("error", "paused", "cancelled")) {
                    fail("Descarga depot $depotId", snap.errorCode ?: snap.phase)
                }
            }
            delay(POLL_MS)
        }
        fail("Descarga depot $depotId", "TIMEOUT")
    }

    private suspend fun awaitInstallation(
        appId: Long,
        target: String,
        timeoutMs: Long,
        onProgress: (SteamLiteInstallationState) -> Unit = {},
    ): SteamLiteInstallationState {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            currentCoroutineContext().ensureActive()
            val snap = withContext(Dispatchers.IO) { SteamLiteEngine.installationSnapshot() }
            if (snap.appId == appId) {
                onProgress(snap)
                if (snap.phase == target ||
                    (target == "assembled" && snap.phase == "existing_verified")
                ) return snap
                if (snap.phase in setOf("error", "cancelled")) {
                    fail("Instalación", snap.errorCode ?: snap.phase)
                }
            }
            delay(POLL_MS)
        }
        fail("Instalación", "TIMEOUT")
    }
}
