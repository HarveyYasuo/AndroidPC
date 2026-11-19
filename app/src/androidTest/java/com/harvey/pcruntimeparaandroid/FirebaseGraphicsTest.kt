package com.harvey.pcruntimeparaandroid

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.harvey.pcruntimeparaandroid.data.ads.AdsManager
import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanProbe
import com.harvey.pcruntimeparaandroid.data.runtime.WineNotReadyException
import com.harvey.pcruntimeparaandroid.ui.engines.EnginesViewModel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The APK uploaded to Test Lab runs this suite without console runner arguments. */
class FirebaseGraphicsRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle) {
        super.onCreate(Bundle(arguments).apply {
            putString("class", FirebaseGraphicsTest::class.java.name)
        })
    }
}

@RunWith(AndroidJUnit4::class)
class FirebaseGraphicsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun abreLaAppPreparaElRuntimeYPresentaDirect3D11() {
        assumeTrue("Solo el APK QA de Firebase ejecuta esta prueba", BuildConfig.BUILD_TYPE == "qa")
        assertEquals("Firebase Test Lab debe marcar el dispositivo", "true",
            Settings.System.getString(context.contentResolver, "firebase.test.lab"))
        assertEquals("El runtime requiere ARM64 nativo", "arm64-v8a", Build.SUPPORTED_ABIS.firstOrNull())
        val testAssets = instrumentation.context.assets
        val useIsolatedDrivers = testAssets.list("firebase-gpu").orEmpty().contains("libvulkan_freedreno.so")
        if (useIsolatedDrivers) {
            assumeTrue(
                "La matriz de controladores solo cubre OnePlus 11 (CPH2449) y Pixel 8 con Android 14",
                Build.VERSION.SDK_INT == 34 && Build.MODEL in setOf("CPH2449", "Pixel 8"),
            )
        }
        log("Dispositivo ${Build.MODEL}, API ${Build.VERSION.SDK_INT}")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue("AndroidPC no mostró la pestaña Ajustes",
                device.wait(Until.hasObject(By.pkg(context.packageName).text("Ajustes")), 40_000) == true)
            log("1/4 AndroidPC abrió y mostró su navegación")

            val adsLog = device.executeShellCommand("logcat -d --pid=${Process.myPid()} -s Ads:I '*:S'")
            assertTrue("AdsManager no confirmó el bloqueo de anuncios",
                adsLog.contains("Anuncios desactivados en Firebase Test Lab"))
            assertFalse("Apareció un anuncio durante la prueba", AdsManager.adShowing.value)
            val gpu = AndroidVulkanProbe.probe()
            log("2/4 Anuncios bloqueados. Vulkan Android: ${gpu.diagnostic}")
            assertTrue("Vulkan Android no confirmó hardware: ${gpu.diagnostic}", gpu.hardwareConfirmed)

            lateinit var engines: EnginesViewModel
            scenario.onActivity { activity ->
                engines = ViewModelProvider(activity, EnginesViewModel.Factory)[EnginesViewModel::class.java]
                engines.configureRuntimeAutomatically()
            }
            try {
                val result = runBlocking {
                    withTimeoutOrNull(20 * 60_000L) {
                        engines.runtimeAuto.filterNotNull().first { it.isDone || it.failed || it.unsupported }
                    }
                }
                val state = result ?: engines.runtimeAuto.value
                assertTrue("Runtime incompleto en ${state?.current}: ${state?.log?.takeLast(12)?.joinToString(" | ")}",
                    result != null && result.kitReady && !result.failed && !result.unsupported)
                log("3/4 Runtime preparado con el instalador de AndroidPC")

                val wine = (context.applicationContext as PCLauncherApplication).container.wineManager
                val evidence = ArrayDeque<String>()
                val presented = try {
                    runBlocking {
                        val openDriverAsset = if (useIsolatedDrivers) {
                            { name: String -> testAssets.open("firebase-gpu/$name") }
                        } else null
                        wine.testGuestDxvk(openDriverAsset) { line ->
                            if (evidence.size == 16) evidence.removeFirst()
                            evidence.addLast(line.take(1050))
                            log(line)
                        }
                    }
                } catch (error: WineNotReadyException) {
                    throw AssertionError(
                        "4/4 Direct3D 11/DXVK en ${Build.MODEL}\n" +
                            "Vulkan Android: ${gpu.diagnostic}\n" +
                            (listOfNotNull(error.message) + evidence).joinToString("\n").take(6000),
                        error,
                    )
                }
                assertTrue("DXVK no presentó los colores esperados: ${evidence.takeLast(8).joinToString(" | ")}", presented)
                log("4/4 DXVK presentó 16 frames y Xvfb confirmó los dos colores")
            } finally {
                if (engines.runtimeAuto.value?.isDone != true) scenario.onActivity { engines.cancelRuntimeAuto() }
            }
        }
    }

    private fun log(message: String) = Log.i("AndroidPC-TestLab", message)
}
