package com.harvey.pcruntimeparaandroid.data.ai

import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.data.device.DeviceProfile
import com.harvey.pcruntimeparaandroid.data.engine.EngineCompatibility
import com.harvey.pcruntimeparaandroid.data.repo.SettingsRepository
import org.json.JSONObject

/**
 * Recomendación de motores asistida por IA (DeepSeek), **una sola llamada por
 * dispositivo**.
 *
 * Reparto de responsabilidades: el detector local ([EngineCompatibility]) fija
 * los hechos (qué es compatible); la IA solo **ordena, marca y explica** dentro
 * de lo ya soportado. Nunca puede recomendar algo no compatible.
 *
 * Si no hay clave, no hay red o la respuesta no es válida, [EngineAdvisor.advise]
 * devuelve `null` y la pantalla sigue con el plan local (nada se rompe).
 */
data class EngineAdvice(
    /** Ids de motor en el orden de instalación recomendado (solo compatibles). */
    val order: List<String>,
    /** Motivo corto por motor, para el resaltado de su fila. */
    val highlights: Map<String, String>,
    val note: String? = null,
    val model: String = "",
    val createdAt: Long = 0L,
) {
    fun reasonFor(kindId: String): String? = highlights[kindId]
    fun positionOf(kindId: String): Int? = order.indexOf(kindId).takeIf { it >= 0 }
}

class EngineAdvisor(
    private val client: AiClient,
    private val settingsRepository: SettingsRepository,
    private val apiKey: String = BuildConfig.DEEPSEEK_API_KEY,
    private val baseUrl: String = BuildConfig.DEEPSEEK_BASE_URL,
    private val model: String = BuildConfig.DEEPSEEK_MODEL,
) {

    /** Sin clave configurada el asesor queda inactivo (plan local). */
    val configured: Boolean get() = apiKey.isNotBlank()

    /** Descripción corta para la UI: "deepseek-chat" o null si está inactivo. */
    val label: String? get() = if (configured) model else null

    /**
     * Devuelve la recomendación cacheada para este dispositivo o pide una nueva
     * (una única llamada). Nunca lanza.
     */
    suspend fun advise(profile: DeviceProfile, compat: List<EngineCompatibility>): EngineAdvice? {
        if (!configured) return null
        val supported = compat.filter { it.isSupported }
        if (supported.isEmpty()) return null
        val fingerprint = fingerprint(profile)
        cached(fingerprint)?.let { return it }
        return runCatching {
            val raw = client.completeJson(
                endpoint = endpoint(),
                apiKey = apiKey,
                model = model,
                system = SYSTEM_PROMPT,
                user = buildPrompt(profile, supported),
            )
            val advice = parse(raw, supported) ?: return null
            settingsRepository.setEngineAdvice(fingerprint, serialize(advice))
            advice
        }.getOrNull()
    }

    /** Fuerza una llamada nueva (botón «Re-analizar»). */
    suspend fun reanalyze(profile: DeviceProfile, compat: List<EngineCompatibility>): EngineAdvice? {
        settingsRepository.clearEngineAdvice()
        return advise(profile, compat)
    }

    private suspend fun cached(fingerprint: String): EngineAdvice? {
        val json = settingsRepository.engineAdviceFor(fingerprint) ?: return null
        return runCatching {
            val obj = JSONObject(json)
            EngineAdvice(
                order = obj.optJSONArray("order")?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
                } ?: emptyList(),
                highlights = obj.optJSONObject("highlights")?.let { hl ->
                    hl.keys().asSequence().associateWith { hl.optString(it) }
                } ?: emptyMap(),
                note = obj.optString("note").takeIf { it.isNotBlank() },
                model = obj.optString("model"),
                createdAt = obj.optLong("createdAt"),
            )
        }.getOrNull()?.takeIf { it.order.isNotEmpty() }
    }

    private fun serialize(advice: EngineAdvice): String = JSONObject()
        .put("order", advice.order)
        .put("highlights", JSONObject(advice.highlights as Map<*, *>))
        .put("note", advice.note ?: "")
        .put("model", advice.model)
        .put("createdAt", advice.createdAt)
        .toString()

    /**
     * Valida la respuesta contra el catálogo local: se descartan ids desconocidos
     * y cualquier motor no compatible; los que falten se añaden al final.
     */
    private fun parse(raw: String, supported: List<EngineCompatibility>): EngineAdvice? {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val allowed = supported.map { it.kind.id }.toSet()
        val proposed = json.optJSONArray("order")?.let { arr ->
            (0 until arr.length()).mapNotNull { index -> arr.optString(index).takeIf { it.isNotBlank() } }
        } ?: emptyList()
        val order = (proposed.filter { it in allowed } + supported.map { it.kind.id }).distinct()
        if (order.isEmpty()) return null
        val highlights = mutableMapOf<String, String>()
        json.optJSONObject("highlights")?.keys()?.forEach { key ->
            if (key in allowed) {
                val reason = json.optJSONObject("highlights")?.optString(key).orEmpty().trim().take(140)
                if (reason.isNotEmpty()) highlights[key] = reason
            }
        }
        return EngineAdvice(
            order = order,
            highlights = highlights,
            note = json.optString("note").takeIf { it.isNotBlank() }?.take(200),
            model = model,
            createdAt = System.currentTimeMillis(),
        )
    }

    private fun endpoint(): String {
        val base = baseUrl.trim().trimEnd('/')
        if (base.endsWith("/chat/completions")) return base
        return "$base/chat/completions"
    }

    private fun buildPrompt(profile: DeviceProfile, supported: List<EngineCompatibility>): String {
        val ram = profile.totalMemoryBytes / (1024.0 * 1024.0 * 1024.0)
        val engines = supported.joinToString("\n") { compat ->
            "- ${compat.kind.id} (${compat.kind.displayName}) · estado local: ${compat.status.name} · " +
                "etiqueta: ${compat.badge} · ${compat.summary} · ${compat.detail}"
        }
        return buildString {
            appendLine("Dispositivo:")
            appendLine("- SoC: ${profile.socLabel.ifBlank { "desconocido" }}")
            appendLine("- GPU: ${profile.gpuLabel.ifBlank { "desconocida" }} (familia ${profile.gpu?.family?.name ?: "OTHER"})")
            appendLine("- Arquitectura: ${profile.primaryAbi}")
            appendLine("- RAM: ${"%.1f".format(ram)} GB")
            appendLine("- Android: API ${profile.androidSdk} (${profile.androidRelease})")
            appendLine()
            appendLine("Motores disponibles (ya filtrados por compatibilidad local; NO propongas otros):")
            appendLine(engines)
            appendLine()
            appendLine("Devuelve SOLO un objeto JSON con esta forma exacta:")
            appendLine("""{"order":["id1","id2"],"highlights":{"id":"motivo corto"},"note":"opcional"}""")
            appendLine("Reglas:")
            appendLine("- Usa únicamente los ids listados arriba.")
            appendLine("- No incluyas ningún motor que no aparezca en la lista.")
            appendLine("- \"order\" = orden de instalación recomendado para este hardware.")
            appendLine("- \"highlights\" = para los motores clave, una frase en español (máx. 120 caracteres) sobre qué instalar o activar primero y por qué.")
        }
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "Eres un asesor técnico del launcher AndroidPC (juegos de PC con Wine + Box64 sobre Android arm64). " +
                "Respondes EXCLUSIVAMENTE con un objeto JSON válido, sin texto adicional ni markdown."

        /** Huella del hardware: si cambia, se vuelve a pedir recomendación. */
        fun fingerprint(profile: DeviceProfile): String {
            val ramBucket = profile.totalMemoryBytes / (512L * 1024L * 1024L)
            return listOf(
                profile.socLabel,
                profile.gpuLabel,
                profile.primaryAbi,
                profile.androidSdk.toString(),
                ramBucket.toString(),
            ).joinToString("|")
        }
    }
}
