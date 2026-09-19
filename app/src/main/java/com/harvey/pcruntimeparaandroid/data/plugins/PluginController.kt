package com.harvey.pcruntimeparaandroid.data.plugins

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val Context.pluginDataStore by preferencesDataStore(name = "plugin_state")

/**
 * Registro de plugins (Fase 12).
 *
 * Persiste activación y configuración de cada categoría en DataStore y traduce
 * el plugin FPS a variables de entorno (`DXVK_HUD`, `DXVK_FPS_LIMIT`) que
 * WineManager aplica en los lanzamientos.
 */
class PluginController(private val context: Context) {

    private val enabledKey = stringSetPreferencesKey("enabled")
    private val configKey = stringPreferencesKey("config")
    private val overlayKey = stringPreferencesKey("overlay")

    private val enabledFlow = context.pluginDataStore.data.map { it[enabledKey] ?: emptySet() }
    private val configFlow = context.pluginDataStore.data.map { it[configKey] ?: "{}" }
    private val overlayFlow = context.pluginDataStore.data.map { raw -> parseOverlays(raw[overlayKey]) }

    val plugins: StateFlow<List<PluginRuntime>> =
        combine(enabledFlow, configFlow, overlayFlow) { enabled, rawConfig, overlays ->
            val json = runCatching { JSONObject(rawConfig) }.getOrDefault(JSONObject())
            PluginCatalog.all.values.map { base ->
                val manifest = overlays[base.id]?.merge(base) ?: base
                PluginRuntime(
                    manifest = manifest,
                    enabled = manifest.id in enabled,
                    config = buildMap {
                        val node = json.optJSONObject(manifest.id) ?: return@buildMap
                        val keys = node.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            put(k, node.optString(k))
                        }
                    },
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, PluginCatalog.all.values.map { PluginRuntime(it) })

    @Volatile
    private var envCache: Map<String, String> = emptyMap()

    init {
        scope.launch(Dispatchers.IO) { refreshEnvCache() }
    }

    /** Variables de entorno alimentadas por plugins (lectura en caliente). */
    fun environment(): Map<String, String> = envCache

    suspend fun setEnabled(pluginId: String, enabled: Boolean) {
        context.pluginDataStore.edit { prefs ->
            val set = (prefs[enabledKey] ?: emptySet()).toMutableSet()
            if (enabled) set.add(pluginId) else set.remove(pluginId)
            prefs[enabledKey] = set
        }
        refreshEnvCache()
    }

    suspend fun setConfig(pluginId: String, config: Map<String, String>) {
        val raw = context.pluginDataStore.data.first()[configKey] ?: "{}"
        val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val node = json.optJSONObject(pluginId) ?: JSONObject()
        config.forEach { (k, v) -> node.put(k, v) }
        json.put(pluginId, node)
        context.pluginDataStore.edit { prefs -> prefs[configKey] = json.toString() }
        refreshEnvCache()
    }

    /**
     * Fase 14 — Aplica las actualizaciones remotas de plugins persistiendo
     * los overlays; los manifiestos efectivos se recalculan en [plugins].
     */
    suspend fun applyOverlays(overlays: Map<String, PluginOverlay>) {
        if (overlays.isEmpty()) return
        val json = JSONObject()
        overlays.forEach { (id, overlay) ->
            val node = JSONObject().put("version", overlay.version)
            overlay.name?.let { node.put("name", it) }
            overlay.summary?.let { node.put("summary", it) }
            overlay.fields?.let { fields ->
                val arr = JSONArray()
                fields.forEach { f ->
                    arr.put(
                        JSONObject()
                            .put("id", f.id)
                            .put("label", f.label)
                            .put("type", f.type.name)
                            .put("default", f.default)
                            .put("hint", f.hint ?: "")
                    )
                }
                node.put("fields", arr)
            }
            json.put(id, node)
        }
        context.pluginDataStore.edit { prefs -> prefs[overlayKey] = json.toString() }
        refreshEnvCache()
    }

    /** Overlays actualmente aplicados (para mostrar versión en el actualizador). */
    suspend fun appliedOverlays(): Map<String, PluginOverlay> = parseOverlays(
        context.pluginDataStore.data.first()[overlayKey]
    )

    private fun parseOverlays(raw: String?): Map<String, PluginOverlay> {
        if (raw.isNullOrBlank()) return emptyMap()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val result = mutableMapOf<String, PluginOverlay>()
        root.keys().forEach { id ->
            val node = root.optJSONObject(id) ?: return@forEach
            result[id] = PluginOverlay(
                version = node.optString("version"),
                name = node.optString("name").takeIf { it.isNotBlank() },
                summary = node.optString("summary").takeIf { it.isNotBlank() },
                fields = node.optJSONArray("fields")?.let { arr ->
                    buildList {
                        for (i in 0 until arr.length()) {
                            val f = arr.optJSONObject(i) ?: continue
                            add(
                                PluginField(
                                    id = f.optString("id"),
                                    label = f.optString("label"),
                                    type = runCatching { PluginFieldType.valueOf(f.optString("type")) }
                                        .getOrDefault(PluginFieldType.TEXT),
                                    default = f.optString("default"),
                                    hint = f.optString("hint").takeIf { it.isNotBlank() },
                                )
                            )
                        }
                    }
                },
            )
        }
        return result
    }

    private suspend fun refreshEnvCache() {
        val list = context.pluginDataStore.data.first()[enabledKey] ?: emptySet()
        if (PluginCatalog.ID_FPS !in list) {
            envCache = emptyMap()
            return
        }
        val raw = context.pluginDataStore.data.first()[configKey] ?: "{}"
        val node = runCatching { JSONObject(raw).optJSONObject(PluginCatalog.ID_FPS) }.getOrNull()
        val limit = node?.optString("fpsLimit")?.toIntOrNull()?.takeIf { it > 0 }
        envCache = buildMap {
            put("DXVK_HUD", "fps,frametimes")
            // Variable real de DXVK para limitar FPS (antes "DXVK_FPS_LIMIT", inexistente).
            if (limit != null) put("DXVK_FRAME_RATE", limit.toString())
        }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob())
    }
}