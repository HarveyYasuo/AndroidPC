package com.harvey.pcruntimeparaandroid.data.update

import com.harvey.pcruntimeparaandroid.data.engine.EngineCatalog
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.plugins.PluginCatalog
import com.harvey.pcruntimeparaandroid.data.plugins.PluginField
import com.harvey.pcruntimeparaandroid.data.plugins.PluginFieldType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fase 14 — Fuente de actualizaciones.
 *
 * Un manifiesto JSON remoto describe las últimas versiones de los motores
 * (wine, box64, dxvk, vkd3d-proton, mesa, turnip) y de los plugins. Si la
 * red no está disponible se degrada al catálogo embebido, de modo que la
 * aplicación nunca se queda sin fuentes.
 *
 * Esquema esperado del manifiesto:
 * ```
 * {
 *   "engines": [
 *     { "kind":"wine", "version":"11.0", "url":"...", "sha256":"...",
 *       "sizeBytes": 0, "abi": null, "minSdk": 0 }, ...
 *   ],
 *   "plugins": [
 *     { "id":"fps", "version":"1.2.0", "name":"...", "summary":"...",
 *       "fields":[ {"id":"fpsLimit","label":"...","type":"NUMBER","default":"0"} ] }, ...
 *   ]
 * }
 * ```
 */
interface UpdateSource {
    /** Devuelve null si la fuente no está disponible (sin red, error, vacío). */
    suspend fun fetch(): UpdateManifest?
}

/** Fuente remota vía HTTP(S) con timeouts de red y degradación segura. */
class RemoteUpdateSource() : UpdateSource {

    override suspend fun fetch(): UpdateManifest? = withContext(Dispatchers.IO) {
        runCatching { fetchBlocking() }.getOrNull()
    }

    private fun fetchBlocking(): UpdateManifest {
        val connection = URL(MANIFEST_URL).openConnection() as HttpURLConnection
        connection.apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "PCRuntimeParaAndroid/0.1")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) throw UpdateSourceException("HTTP $code")
            val raw = connection.inputStream.bufferedReader().use { it.readText() }
            if (raw.isBlank()) throw UpdateSourceException("Manifiesto vacío")
            parse(raw)
        } finally {
            connection.disconnect()
        }
    }

    private fun parse(raw: String): UpdateManifest {
        val root = JSONObject(raw)
        val engines = mutableListOf<RemoteEngineEntry>()
        root.optJSONArray("engines")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                engines += RemoteEngineEntry(
                    kind = item.optString("kind"),
                    version = item.optString("version"),
                    url = item.optString("url"),
                    sha256 = item.optString("sha256"),
                    sizeBytes = item.optLong("sizeBytes", 0L),
                    abi = item.optString("abi").takeIf { it.isNotBlank() },
                    minSdk = item.optInt("minSdk", 0),
                )
            }
        }
        val plugins = mutableListOf<RemotePluginEntry>()
        root.optJSONArray("plugins")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                plugins += RemotePluginEntry(
                    id = item.optString("id"),
                    version = item.optString("version"),
                    name = item.optString("name").takeIf { it.isNotBlank() },
                    summary = item.optString("summary").takeIf { it.isNotBlank() },
                    fields = item.optJSONArray("fields")?.let { parseFields(it) },
                )
            }
        }
        return UpdateManifest(engines, plugins)
    }

    private fun parseFields(arr: JSONArray): List<PluginField> {
        val fields = mutableListOf<PluginField>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            fields += PluginField(
                id = item.optString("id"),
                label = item.optString("label"),
                type = when (item.optString("type")) {
                    "TOGGLE" -> PluginFieldType.TOGGLE
                    "NUMBER" -> PluginFieldType.NUMBER
                    else -> PluginFieldType.TEXT
                },
                default = item.optString("default"),
                hint = item.optString("hint").takeIf { it.isNotBlank() },
            )
        }
        return fields
    }

    companion object {
        /**
         * Endpoint del manifiesto de actualizaciones. En producción apunta
         * al servidor propio del launcher (cambiar antes de publicar).
         */
        private const val MANIFEST_URL = "https://example.com/pc-runtime/update-manifest.json"
    }
}

/** Fuente embebida: construye el manifiesto desde los catálogos integrados. */
object EmbeddedUpdateSource : UpdateSource {
    override suspend fun fetch(): UpdateManifest? = UpdateManifest(
        engines = EngineKind.entries.flatMap { kind -> EngineCatalog.releasesFor(kind) }
            .map { release ->
                RemoteEngineEntry(
                    kind = release.kind,
                    version = release.version,
                    url = release.url,
                    sha256 = release.sha256,
                    sizeBytes = release.sizeBytes,
                    abi = release.abi,
                    minSdk = release.minSdk,
                )
            },
        plugins = PluginCatalog.all.values.map { manifest ->
            RemotePluginEntry(
                id = manifest.id,
                version = "v${manifest.version}",
                name = manifest.name,
                summary = manifest.summary,
                fields = manifest.fields,
            )
        },
    )
}

class UpdateSourceException(message: String) : Exception(message)