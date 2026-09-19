package com.harvey.pcruntimeparaandroid.data.plugins

/**
 * Fase 12 — Sistema de plugins.
 *
 * El launcher expone un registro de capacidades ampliable: cada plugin posee
 * un manifiesto, una categoría y un conjunto de parámetros de configuración
 * persistidos en DataStore. Los plugins se agrupan por categoría:
 * Traductor, Overlay, FPS, Grabador, Mods e IA.
 */
enum class PluginCategory(val label: String) {
    TRANSLATOR("Traductor"),
    FPS("FPS"),
    RECORDER("Grabador"),
    MODS("Mods"),
    AI("IA"),
}

enum class PluginFieldType { TOGGLE, NUMBER, TEXT }

data class PluginField(
    val id: String,
    val label: String,
    val type: PluginFieldType,
    val default: String = "",
    val hint: String? = null,
)

data class PluginManifest(
    val id: String,
    val category: PluginCategory,
    val name: String,
    val summary: String,
    val version: Int = 1,
    /** Versión publicada aplicada por el actualizador (Fase 14). */
    val versionLabel: String? = null,
    val fields: List<PluginField> = emptyList(),
)

/**
 * Fase 14 — Actualizador de plugins. Una actualización remota de un plugin
 * sustituye los metadatos y opciones configurables sin reinstalar la app,
 * aplicándose sobre el manifiesto base mediante [merge].
 */
data class PluginOverlay(
    val version: String,
    val name: String? = null,
    val summary: String? = null,
    val fields: List<PluginField>? = null,
) {
    fun merge(base: PluginManifest): PluginManifest = base.copy(
        name = name ?: base.name,
        summary = summary ?: base.summary,
        fields = fields ?: base.fields,
        versionLabel = version,
    )
}

/** Estado vivo de un plugin tal y como lo ve la UI. */
data class PluginRuntime(
    val manifest: PluginManifest,
    val enabled: Boolean = false,
    val config: Map<String, String> = emptyMap(),
) {
    fun value(field: PluginField): String = config[field.id] ?: field.default
    val name: String get() = manifest.name
    val category: PluginCategory get() = manifest.category
}