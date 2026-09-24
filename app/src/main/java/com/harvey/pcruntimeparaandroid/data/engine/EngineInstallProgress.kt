package com.harvey.pcruntimeparaandroid.data.engine

/** Progreso de una instalación en curso. */
data class EngineInstallProgress(
    val kind: String,
    val version: String,
    val stage: String,
    /** Fracción completada (0..1); null si el total es desconocido. */
    val fraction: Float? = null,
    /** Bytes descargados de la pieza actual (para mostrar MB y velocidad). */
    val writtenBytes: Long? = null,
    /** Tamaño total de la pieza actual, si el servidor lo publica. */
    val totalBytes: Long? = null,
)

class EngineException(message: String) : Exception(message)

class EngineCancelledException : Exception("Instalación cancelada")

/**
 * Reintentos de descarga con reanudación (HTTP `Range`) ante cortes de red.
 * Sin esto, cerrar la app o perder la conexión obligaba a empezar de cero
 * (solo `wine-android` son ~450 MB).
 */
internal const val DOWNLOAD_MAX_ATTEMPTS = 4
internal const val DOWNLOAD_RETRY_DELAY_MS = 2_000L
internal const val HTTP_PARTIAL_CONTENT = 206