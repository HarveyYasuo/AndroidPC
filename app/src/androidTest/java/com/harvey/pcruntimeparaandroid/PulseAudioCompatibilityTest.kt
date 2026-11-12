package com.harvey.pcruntimeparaandroid

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.harvey.pcruntimeparaandroid.data.audio.PulseAudioManager
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Comprueba carga nativa, migración de módulos, página real y sink AAudio. */
@RunWith(AndroidJUnit4::class)
class PulseAudioCompatibilityTest {
    @Test
    fun updatesModulesAndCreatesAAudioSink() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val container = (context.applicationContext as PCLauncherApplication).container
        val manager = PulseAudioManager(context, container.runtimeResolver)
        val modules = File(context.filesDir, "pulseaudio/modules").apply { mkdirs() }
        // Simula una instalación anterior con módulos extraídos incompatibles.
        File(modules, "module-aaudio-sink.so").writeText("obsolete module")
        try {
            assertTrue("PulseAudio no creó el socket; revisar logcat -s PulseAudio", manager.start())
            context.assets.list("pulseaudio/modules").orEmpty().forEach { name ->
                if (name.endsWith(".so")) {
                    val expected = context.assets.open("pulseaudio/modules/$name").use { it.readBytes() }
                    assertArrayEquals(name, expected, File(modules, name).readBytes())
                }
            }
            val probe = File(instrumentation.context.applicationInfo.nativeLibraryDir, "libaudio16probe.so")
            assertTrue("Compilar el probe con scripts/audio-build/build.sh antes del APK androidTest", probe.isFile)
            val result = File(context.cacheDir, "audio16-probe.log")
            val process = ProcessBuilder(
                probe.absolutePath,
                "unix:${container.runtimeResolver.runtimeDir}/tmp/.sound/PS0",
            ).apply {
                environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
                redirectErrorStream(true)
                redirectOutput(result)
            }.start()
            try {
                assertTrue("Probe agotó el tiempo", process.waitFor(20, TimeUnit.SECONDS))
                val output = result.readText()
                assertEquals(output, 0, process.exitValue())
                assertTrue(output, output.contains("sink=AAudioSink"))
                android.util.Log.i("Audio16Test", output)
            } finally {
                process.destroy()
            }
        } finally {
            manager.stop()
        }
    }
}
