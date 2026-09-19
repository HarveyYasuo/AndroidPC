package com.harvey.pcruntimeparaandroid.data.record

import android.content.Context
import android.media.projection.MediaProjection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Controlador único de grabación (Fase 12): mantiene el proyección activa del
 * MediaProjection entre pantallas y permite iniciar/detener grabaciones.
 */
class RecorderController(private val context: Context) {

    private val _recorderFile = MutableStateFlow<String?>(null)
    val recordingFile: StateFlow<String?> = _recorderFile.asStateFlow()

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    @Volatile
    private var recorder: ScreenRecorder? = null

    /** ¿Consigue de captura activo y en curso? */
    val isRecording: Boolean
        get() = recorder?.isRecording == true

    private val recordingsDir get() = context.filesDir.let { File(it, "recordings").apply { mkdirs() } }

    /** Inicia la grabación con el MediaProjection aprobado. */
    fun start(projection: MediaProjection, width: Int, height: Int, density: Int, maxMinutes: Int = 5) {
        stop()
        _recording.value = true
        val base = System.currentTimeMillis()
        val file = File(recordingsDir, "grabacion-$base.mp4")
        val rec = ScreenRecorder(projection, width, height, density, file, maxMinutes)
        recorder = rec
        rec.start { ok ->
            _recording.value = false
            if (ok && file.exists()) {
                _recorderFile.value = file.absolutePath
            } else {
                file.delete()
            }
        }
    }

    fun stop() {
        recorder?.stop()
        recorder = null
    }
}