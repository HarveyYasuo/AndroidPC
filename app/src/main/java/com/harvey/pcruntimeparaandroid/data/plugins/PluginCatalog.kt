package com.harvey.pcruntimeparaandroid.data.plugins

/**
 * Catálogo de plugins integrados del launcher. Cada entrada define los
 * parámetros configurables que su panel de la interfaz edita.
 */
object PluginCatalog {

    const val ID_FPS = "fps"
    const val ID_TRANSLATOR = "translator"
    const val ID_RECORDER = "recorder"
    const val ID_MODS = "mods"
    const val ID_AI = "ai"

    val all: Map<String, PluginManifest> = listOf(
        PluginManifest(
            id = ID_FPS,
            category = PluginCategory.FPS,
            name = "Medidor y tope de FPS",
            summary = "Muestra el HUD de FPS de DXVK en el juego y limita la velocidad de fotogramas.",
            fields = listOf(
                PluginField("fpsLimit", "Tope de FPS (0 = sin límite)", PluginFieldType.NUMBER, "0", "0 para ilimitado"),
            ),
        ),
        PluginManifest(
            id = ID_TRANSLATOR,
            category = PluginCategory.TRANSLATOR,
            name = "Traductor de títulos",
            summary = "Crea un alias traducido para los juegos de la biblioteca sin renombrar archivos.",
            fields = emptyList(),
        ),
        PluginManifest(
            id = ID_RECORDER,
            category = PluginCategory.RECORDER,
            name = "Grabador de pantalla",
            summary = "Graba la pantalla de la partida a vídeo (MP4) usando MediaProjection.",
            fields = listOf(
                PluginField("maxMinutes", "Duración máxima (min)", PluginFieldType.NUMBER, "5"),
            ),
        ),
        PluginManifest(
            id = ID_MODS,
            category = PluginCategory.MODS,
            name = "Gestor de mods",
            summary = "Importa mods y aplica/revierte cambios sobre juegos internos con copia de seguridad.",
            fields = emptyList(),
        ),
        PluginManifest(
            id = ID_AI,
            category = PluginCategory.AI,
            name = "Asistente IA",
            summary = "Sugiere informes de compatibilidad y soluciones conectando a una API compatible.",
            fields = listOf(
                PluginField("endpoint", "Endpoint (OpenAI-compatible)", PluginFieldType.TEXT, "https://api.openai.com/v1/chat/completions"),
                PluginField("apiKey", "Clave API", PluginFieldType.TEXT),
                PluginField("model", "Modelo", PluginFieldType.TEXT, "gpt-4o-mini"),
            ),
        ),
    ).associateBy { it.id }
}