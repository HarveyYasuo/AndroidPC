package com.harvey.pcruntimeparaandroid.data.display

/** Estado del ciclo de vida del servidor X embebido. */
sealed interface XServerState {
    /** Aún no se ha arrancado en esta sesión. */
    data object Idle : XServerState

    /** Proceso lanzado; esperando el socket X y el primer frame. */
    data object Starting : XServerState

    /** Operativo: hay socket X y framebuffer disponible. */
    data class Running(val config: DisplayConfig) : XServerState

    /** Falló el arranque (falta Xvfb, timeout, error de proceso…). */
    data class Failed(val message: String) : XServerState

    /** Detenido por el usuario o al terminar la sesión. */
    data object Stopped : XServerState
}
