package com.harvey.pcruntimeparaandroid.data.engine

/** Progreso de una instalación en curso. */
data class EngineInstallProgress(
    val kind: String,
    val version: String,
    val stage: String,
    /** Fracción completada (0..1); null si el total es desconocido. */
    val fraction: Float? = null,
)

class EngineException(message: String) : Exception(message)

class EngineCancelledException : Exception("Instalación cancelada")