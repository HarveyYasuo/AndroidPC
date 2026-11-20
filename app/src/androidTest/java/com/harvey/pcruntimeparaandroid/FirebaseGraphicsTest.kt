package com.harvey.pcruntimeparaandroid

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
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
import com.harvey.pcruntimeparaandroid.data.runtime.HardwareGpuPolicy
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitCatalog
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitInstaller
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent
import com.harvey.pcruntimeparaandroid.data.runtime.WineNotReadyException
import com.harvey.pcruntimeparaandroid.ui.engines.EnginesViewModel
import com.harvey.pcruntimeparaandroid.ui.engines.RuntimeAutoUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest

/** Test Lab runs this suite by default. ADB can opt in to the interactive Adreno probe. */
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
        assumeTrue("Solo el APK de QA ejecuta esta prueba", BuildConfig.BUILD_TYPE == "qa")
        val interactiveAdb = InstrumentationRegistry.getArguments().getString("androidpcInteractiveGpu") == "true"
        if (interactiveAdb) {
            assertTrue(
                "La prueba por ADB requiere Galaxy S23+ con API 34 (detectado ${Build.MODEL}/${Build.DEVICE}, API ${Build.VERSION.SDK_INT})",
                HardwareGpuPolicy.supportsInteractiveAdrenoProbe(
                    Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.DEVICE, Build.MODEL,
                ),
            )
        } else {
            assertEquals("Firebase Test Lab debe marcar el dispositivo", "true",
                Settings.System.getString(context.contentResolver, "firebase.test.lab"))
        }
        assertEquals("El runtime requiere ARM64 nativo", "arm64-v8a", Build.SUPPORTED_ABIS.firstOrNull())
        val testAssets = instrumentation.context.assets
        val firebaseAssets = testAssets.list("firebase-gpu").orEmpty()
        val useIsolatedDrivers = "libvulkan_freedreno.so" in firebaseAssets
        if (interactiveAdb) {
            val required = listOf("libvulkan_freedreno.so", "libxcb-keysyms.so.1", "rootfs.bin", "wine-android.bin")
            val missing = required.filterNot { it in firebaseAssets }
            assertTrue("Faltan assets de QA para ADB: ${missing.joinToString()}", missing.isEmpty())
        } else if (useIsolatedDrivers) {
            assumeTrue(
                "La matriz de controladores solo cubre OnePlus 11 (CPH2449) y Pixel 8 con Android 14",
                Build.VERSION.SDK_INT == 34 && Build.MODEL in setOf("CPH2449", "Pixel 8"),
            )
        }
        log("Dispositivo ${Build.MODEL}, API ${Build.VERSION.SDK_INT}")
        if (interactiveAdb) log("QA por ADB en ${Build.DEVICE}; anuncios según la configuración habitual.")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue("AndroidPC no mostró la pestaña Ajustes",
                device.wait(Until.hasObject(By.pkg(context.packageName).text("Ajustes")), 40_000) == true)
            log("1/4 AndroidPC abrió y mostró su navegación")

            if (!interactiveAdb) {
                val adsLog = device.executeShellCommand("logcat -d --pid=${Process.myPid()} -s Ads:I '*:S'")
                assertTrue("AdsManager no confirmó el bloqueo de anuncios",
                    adsLog.contains("Anuncios desactivados en Firebase Test Lab"))
                assertFalse("Apareció un anuncio durante la prueba", AdsManager.adShowing.value)
            }
            val gpu = AndroidVulkanProbe.probe()
            val adsStatus = if (interactiveAdb) "" else "Anuncios bloqueados. "
            log("2/4 ${adsStatus}Vulkan Android: ${gpu.diagnostic}")
            assertTrue("Vulkan Android no confirmó hardware: ${gpu.diagnostic}", gpu.hardwareConfirmed)
            if (interactiveAdb) assertTrue("Vulkan Android debe identificar Adreno 740: ${gpu.diagnostic}",
                HardwareGpuPolicy.isAdreno740(gpu.deviceName.orEmpty()))

            val container = (context.applicationContext as PCLauncherApplication).container
            if (useIsolatedDrivers) runBlocking {
                val installer = container.runtimeKitInstaller
                cacheRuntimeAsset(installer, RuntimeSetupComponent.ROOTFS, "rootfs.bin")
                if ("wine-android.bin" in firebaseAssets) {
                    cacheRuntimeAsset(installer, RuntimeSetupComponent.WINE_ANDROID, "wine-android.bin")
                }
            }
            lateinit var engines: EnginesViewModel
            scenario.onActivity { activity ->
                engines = ViewModelProvider(activity, EnginesViewModel.Factory)[EnginesViewModel::class.java]
                engines.configureRuntimeAutomatically()
            }
            try {
                val timeoutMinutes = if (useIsolatedDrivers) 35 else 20
                val started = SystemClock.elapsedRealtime()
                val result = runBlocking {
                    val heartbeat = launch {
                        while (true) {
                            delay(60_000)
                            val elapsed = (SystemClock.elapsedRealtime() - started) / 1000L
                            log("[RUNTIME-SETUP] ${elapsed}s, ${describeRuntime(engines.runtimeAuto.value)}")
                        }
                    }
                    try {
                        withTimeoutOrNull(timeoutMinutes * 60_000L) {
                            var lastStep = -1
                            engines.runtimeAuto.filterNotNull().first { state ->
                                if (state.done != lastStep) {
                                    log("[RUNTIME-SETUP] ${describeRuntime(state)}")
                                    lastStep = state.done
                                }
                                state.isDone || state.failed || state.unsupported
                            }
                        }
                    } finally {
                        heartbeat.cancel()
                    }
                }
                val state = result ?: engines.runtimeAuto.value
                val reason = if (result == null) "Se agotó el límite de $timeoutMinutes min" else "El instalador terminó"
                val details = state?.log.orEmpty().takeLast(12).joinToString(" | ") { it.take(180) }
                if (result == null || !result.kitReady || result.failed || result.unsupported) {
                    val message = "Runtime incompleto. $reason. ${describeRuntime(state)}. $details"
                    log("[RUNTIME-SETUP] $message")
                    throw AssertionError(message)
                }
                log("3/4 Runtime preparado con el instalador de AndroidPC")

                val wine = container.wineManager
                val evidence = ArrayDeque<String>()
                val presented = try {
                    runBlocking {
                        val openDriverAsset = if (useIsolatedDrivers) {
                            { name: String -> testAssets.open("firebase-gpu/$name") }
                        } else null
                        wine.testGuestDxvk(openDriverAsset, interactiveAdb = interactiveAdb) { line ->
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
                assertTrue("El sondeo Wine/DXVK no se completó: ${evidence.takeLast(8).joinToString(" | ")}", presented)
                log("4/4 DXVK presentó 16 frames y Xvfb confirmó los dos colores")
            } finally {
                if (engines.runtimeAuto.value?.isDone != true) scenario.onActivity { engines.cancelRuntimeAuto() }
            }
        }
    }

    private suspend fun cacheRuntimeAsset(
        installer: RuntimeKitInstaller,
        kind: RuntimeSetupComponent,
        asset: String,
    ): Unit = withContext(Dispatchers.IO) {
        val release = checkNotNull(RuntimeKitCatalog.component(kind))
        val archive = installer.cachedArchive(release)
        if (installer.isInstalled(release) || archive.exists()) return@withContext
        // The existing installer validates this same archive again and handles extraction.
        val temporary = File.createTempFile("firebase-${release.id}-", ".part", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = DigestInputStream(instrumentation.context.assets.open("firebase-gpu/$asset"), digest)
                .use { input -> temporary.outputStream().use { input.copyTo(it, bufferSize = 64 * 1024) } }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            check(bytes == release.sizeBytes && hash.equals(release.sha256, ignoreCase = true)) {
                "El componente ${release.id} incluido no coincide con el catálogo (bytes=$bytes, SHA-256=$hash)."
            }
            try {
                Files.move(temporary.toPath(), archive.toPath())
                log("[RUNTIME-SETUP] ${release.id} ${release.version} desde el APK de prueba ($bytes bytes, SHA-256 verificado).")
            } catch (_: FileAlreadyExistsException) {
                log("[RUNTIME-SETUP] Se conserva el archivo de ${release.id} que ya está en caché.")
            }
        } finally {
            temporary.delete()
        }
    }

    private fun describeRuntime(state: RuntimeAutoUi?): String {
        if (state == null) return "Sin estado del instalador"
        val progress = state.writtenBytes?.let { " ($it/${state.totalBytes ?: "?"} bytes)" }.orEmpty()
        return "${state.done}/${state.total} pasos, ${state.current?.take(160) ?: "sin etapa"}$progress"
    }

    private fun log(message: String) = Log.i("AndroidPC-TestLab", message)
}
