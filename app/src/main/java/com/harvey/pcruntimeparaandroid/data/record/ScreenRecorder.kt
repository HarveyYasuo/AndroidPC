package com.harvey.pcruntimeparaandroid.data.record

import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Grabador de pantalla (Fase 12): captura el buffer del MediaProjection directo
 * al encoder H.264 y lo muxa en un .mp4. El virtual display se alimenta desde
 * la superficie de entrada del codec, evitando copias intermedias.
 */
class ScreenRecorder(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val density: Int,
    private val output: File,
    private val maxMinutes: Int = 5,
) {

    private val running = AtomicBoolean(false)

    fun start(onFinished: (Boolean) -> Unit = {}) {
        if (running.get()) return
        running.set(true)
        val thread = HandlerThread("ScreenRecorder")
        thread.start()
        Handler(thread.looper).post {
            try {
                encode()
                onFinished(true)
            } catch (e: Exception) {
                Log.w("ScreenRecorder", "Error durante la grabación", e)
                onFinished(false)
            } finally {
                running.set(false)
                runCatching { thread.quitSafely() }
            }
        }
    }

    fun stop() {
        running.set(false)
    }

    val isRecording: Boolean get() = running.get()

    private fun encode() {
        val w = width.coerceIn(1, 1280)
        val h = height.coerceIn(1, 1280)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        val inputSurface = encoder.createInputSurface()
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var trackIndex = -1
        var hasFrames = false

        projection.createVirtualDisplay(
            "pcr-recorder",
            w, h, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface, null, null,
        )

        val info = MediaCodec.BufferInfo()
        val maxRun = maxMinutes * 60_000L
        val start = System.currentTimeMillis()
        try {
            while (running.get() && System.currentTimeMillis() - start < maxRun) {
                when (val outIndex = encoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                    else -> {
                        val buffer = encoder.getOutputBuffer(outIndex)
                        if (info.size > 0) {
                            if (!muxerStarted) {
                                trackIndex = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                            if (buffer != null) {
                                hasFrames = true
                                info.presentationTimeUs = (System.currentTimeMillis() - start) * 1000
                                muxer.writeSampleData(trackIndex, buffer, info)
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                    }
                }
            }
        } finally {
            running.set(false)
            inputSurface.release()
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
            runCatching { encoder.stop() }
            encoder.release()
            runCatching { projection.stop() }
            if (!hasFrames && output.exists()) output.delete()
        }
    }
}