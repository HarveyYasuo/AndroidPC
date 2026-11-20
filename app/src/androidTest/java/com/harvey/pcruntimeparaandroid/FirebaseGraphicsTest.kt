package com.harvey.pcruntimeparaandroid

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.net.Uri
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
import com.harvey.pcruntimeparaandroid.data.db.GameEntity
import com.harvey.pcruntimeparaandroid.data.display.FrameBuffer
import com.harvey.pcruntimeparaandroid.data.engine.EngineInstaller
import com.harvey.pcruntimeparaandroid.data.engine.EngineKind
import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanProbe
import com.harvey.pcruntimeparaandroid.data.runtime.AndroidVulkanResult
import com.harvey.pcruntimeparaandroid.data.runtime.FirebaseQaRoute
import com.harvey.pcruntimeparaandroid.data.runtime.HardwareGpuPolicy
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitCatalog
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeKitInstaller
import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeSetupComponent
import com.harvey.pcruntimeparaandroid.data.runtime.WineNotReadyException
import com.harvey.pcruntimeparaandroid.ui.engines.EnginesViewModel
import com.harvey.pcruntimeparaandroid.ui.engines.RuntimeAutoUi
import com.harvey.pcruntimeparaandroid.ui.library.LibraryViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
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
        val arguments = InstrumentationRegistry.getArguments()
        val interactiveAdb = arguments.getString("androidpcInteractiveGpu") == "true"
        val testDoom64 = arguments.getString("androidpcQaDoom64") == "true"
        if (testDoom64) assertTrue("DOOM 64 requiere el sondeo interactivo por ADB.", interactiveAdb)
        val adrenoChip = HardwareGpuPolicy.qaAdrenoChip(
            Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.DEVICE, Build.MODEL, interactiveAdb,
        )
        if (interactiveAdb) {
            assertTrue(
                "La prueba por ADB requiere Galaxy S23+ o OnePlus 10T con API 34 " +
                    "(detectado ${Build.MODEL}/${Build.DEVICE}, API ${Build.VERSION.SDK_INT}).",
                adrenoChip != null,
            )
        } else {
            assertEquals("Firebase Test Lab debe marcar el dispositivo", "true",
                Settings.System.getString(context.contentResolver, "firebase.test.lab"))
        }
        val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull()
        if (interactiveAdb) assertEquals("El runtime requiere ARM64 nativo", "arm64-v8a", primaryAbi)
        val testAssets = instrumentation.context.assets
        if (testDoom64) assertTrue(
            "Falta el ejecutable de DOOM 64 en el APK de instrumentación.",
            "DOOM64_x64.exe" in testAssets.list("qa-doom64").orEmpty(),
        )
        val firebaseAssets = testAssets.list("firebase-gpu").orEmpty()
        val useIsolatedDrivers = "libvulkan_freedreno.so" in firebaseAssets
        if (interactiveAdb) {
            val required = listOf("libvulkan_freedreno.so", "libxcb-keysyms.so.1", "rootfs.bin", "wine-android.bin")
            val missing = required.filterNot { it in firebaseAssets }
            assertTrue("Faltan assets de QA para ADB: ${missing.joinToString()}", missing.isEmpty())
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
            val route = if (!interactiveAdb) HardwareGpuPolicy.firebaseQaRoute(
                Build.VERSION.SDK_INT, primaryAbi, adrenoChip != null || Build.MODEL == "Pixel 8",
                listOf("libvulkan_freedreno.so", "libxcb-keysyms.so.1", "rootfs.bin", "wine-android.bin", "dxvk.bin")
                    .all { it in firebaseAssets },
                gpu,
            ) else null
            if (route != null) {
                logAreRoute(route, primaryAbi, gpu)
                if (!route.runsDxvk) return@use
            }
            assertTrue("Vulkan Android no confirmó hardware: ${gpu.diagnostic}", gpu.hardwareConfirmed)
            if (adrenoChip != null) assertTrue("Vulkan Android debe identificar Adreno $adrenoChip: ${gpu.diagnostic}",
                HardwareGpuPolicy.matchesAdrenoChip(gpu.deviceName.orEmpty(), adrenoChip))

            val fromReference = route == FirebaseQaRoute.TURNIP_730_REFERENCE
            val panvkCandidate = route == FirebaseQaRoute.PANVK_G57_CANDIDATE
            val pinnedDxvk = fromReference || panvkCandidate
            val isolatedSmoke = useIsolatedDrivers && !interactiveAdb && (adrenoChip == 730 || pinnedDxvk)
            if (isolatedSmoke) assertTrue("Falta dxvk.bin en el APK de prueba.", "dxvk.bin" in firebaseAssets)
            val container = (context.applicationContext as PCLauncherApplication).container
            if (useIsolatedDrivers) runBlocking {
                val installer = container.runtimeKitInstaller
                cacheRuntimeAsset(installer, RuntimeSetupComponent.ROOTFS, "rootfs.bin")
                if ("wine-android.bin" in firebaseAssets) {
                    cacheRuntimeAsset(installer, RuntimeSetupComponent.WINE_ANDROID, "wine-android.bin")
                }
                if (isolatedSmoke) {
                    val repository = container.engineRepository
                    val dxvk = checkNotNull(repository.latest(EngineKind.DXVK))
                    if (pinnedDxvk) check(dxvk.version == "3.0.2") { "El sondeo aislado requiere DXVK 3.0.2" }
                    val installed = repository.observeInstalled().first()
                    if (installed.none { it.kind == dxvk.kind && it.version == dxvk.version }) {
                        cacheVerifiedArchive(
                            EngineInstaller.cachedArchive(context, dxvk), "DXVK ${dxvk.version}",
                            "dxvk.bin", dxvk.sizeBytes, dxvk.sha256, replacePartial = true,
                        )
                        repository.install(dxvk) { }
                    }
                    if (pinnedDxvk) check(repository.observeInstalled().first().any {
                        it.kind == dxvk.kind && it.version == dxvk.version && it.isActive
                    }) { "DXVK 3.0.2 no está activo" }
                    log("[RUNTIME-SETUP] DXVK ${dxvk.version} preparado para el sondeo aislado.")
                }
            }
            lateinit var engines: EnginesViewModel
            scenario.onActivity { activity ->
                engines = ViewModelProvider(activity, EnginesViewModel.Factory)[EnginesViewModel::class.java]
                if (isolatedSmoke) engines.prepareRuntimeForIsolatedGpuProbe()
                else engines.configureRuntimeAutomatically()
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

                if (testDoom64) {
                    scenario.onActivity { engines.dismissRuntimeAuto() }
                    playDoom64(scenario, testAssets)
                    return
                }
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
                val captures = evidence.filter { " Captura X11: " in it }
                val summary = (captures + evidence.takeLast(8)).distinct().joinToString(" | ")
                assertTrue("El sondeo Wine/DXVK no se completó: $summary", presented)
                log("4/4 DXVK presentó 16 frames y Xvfb confirmó los dos colores")
            } finally {
                if (engines.runtimeAuto.value?.isDone == false) scenario.onActivity { engines.cancelRuntimeAuto() }
            }
        }
    }

    private fun logAreRoute(route: FirebaseQaRoute, abi: String?, gpu: AndroidVulkanResult) {
        val payload = JSONObject()
            .put("schema", 1)
            .put("mode", route.mode)
            .put("reason", route.reason)
            .put("abi", abi ?: JSONObject.NULL)
            .put("android_api", Build.VERSION.SDK_INT)
            .put("hardware_vulkan", gpu.hardwareConfirmed)
            .put("vendor_id", gpu.vendorId?.toLong() ?: JSONObject.NULL)
            .put("device_id", gpu.deviceId?.toLong() ?: JSONObject.NULL)
            .put("vulkan_api", gpu.apiVersion ?: JSONObject.NULL)
        log("ARE_ANDROIDPC_ROUTE $payload")
    }

    private fun playDoom64(scenario: ActivityScenario<MainActivity>, assets: AssetManager) = runBlocking {
        val libraryTab = device.wait(Until.findObject(By.pkg(context.packageName).text("Biblioteca")), 10_000)
            ?: throw AssertionError("No se encontró la pestaña Biblioteca.")
        libraryTab.click()
        val directory = withContext(Dispatchers.IO) {
            Files.createTempDirectory(context.cacheDir.toPath(), "qa-doom64-").toFile()
        }
        var launch: Job? = null
        lateinit var library: LibraryViewModel
        try {
            val game = withContext(Dispatchers.IO) {
                for (name in assets.list("qa-doom64").orEmpty()) {
                    assets.open("qa-doom64/$name").use { input ->
                        File(directory, name).outputStream().use { input.copyTo(it, bufferSize = 64 * 1024) }
                    }
                }
                val exe = File(directory, "DOOM64_x64.exe")
                GameEntity(
                    id = "turnip-qa-doom64", name = "DOOM 64", fileName = exe.name,
                    folderPath = directory.absolutePath, location = "QA", uri = Uri.fromFile(exe).toString(),
                    isContentUri = false, sizeBytes = exe.length(), lastModified = exe.lastModified(),
                    iconPath = null, is64Bit = true, addedAt = System.currentTimeMillis(),
                )
            }
            scenario.onActivity { activity ->
                library = ViewModelProvider(activity, LibraryViewModel.Factory)[LibraryViewModel::class.java]
                launch = library.launchQaDoom64(game) { assets.open("firebase-gpu/$it") }
            }
            val state = withTimeoutOrNull(205_000) {
                library.state.first { it.runTarget?.id == game.id &&
                    (!it.runBusy || it.runLog.any { line -> line.startsWith("[GPU-QA] Lanzando DOOM 64") }) }
            } ?: throw AssertionError("No arrancó DOOM 64: ${library.state.value.runLog.takeLast(6)}")
            assertTrue("DOOM 64 terminó al arrancar: ${state.runMessage} ${state.runLog.takeLast(6)}", state.runBusy)
            val config = checkNotNull(state.displayConfig)
            val framebuffer = File(checkNotNull(state.framebufferPath))
            val frames = withContext(Dispatchers.IO) {
                val reader = FrameBuffer(config)
                val bitmap = Bitmap.createBitmap(config.width, config.height, Bitmap.Config.ARGB_8888)
                try {
                    check(reader.open(framebuffer)) { "Xvfb no publicó el framebuffer de DOOM 64." }
                    withTimeoutOrNull(85_000) {
                        val signatures = mutableSetOf<Long>()
                        while (library.state.value.runBusy && signatures.size < 3) {
                            if (reader.readFrame(bitmap)) {
                                val colors = (1..5).flatMap { row ->
                                    (1..5).map { column -> bitmap.getPixel(config.width * column / 6, config.height * row / 6) }
                                }.toSet()
                                if (colors.size >= 3) signatures += reader.lastSignature
                            }
                            delay(250)
                        }
                        signatures.size
                    }
                } finally {
                    reader.close()
                    bitmap.recycle()
                }
            }
            assertEquals("Xvfb no mostró tres fotogramas distintos: ${library.state.value.runLog.takeLast(6)}", 3, frames)
            log("4/4 DOOM 64 mostró fotogramas distintos en Xvfb. Ventana de 90 s para probar los controles.")
            val exit = withTimeoutOrNull(90_000) { library.state.first { !it.runBusy } }
            assertTrue("DOOM 64 salió durante la observación: ${exit?.runMessage} ${exit?.runLog?.takeLast(6)}", exit == null)
        } finally {
            launch?.let { session ->
                if (session.isActive) scenario.onActivity { library.killRun() }
                withTimeout(15_000) { session.cancelAndJoin() }
            }
            withContext(Dispatchers.IO) { directory.deleteRecursively() }
        }
    }

    private suspend fun cacheRuntimeAsset(
        installer: RuntimeKitInstaller,
        kind: RuntimeSetupComponent,
        asset: String,
    ): Unit = withContext(Dispatchers.IO) {
        val release = checkNotNull(RuntimeKitCatalog.component(kind))
        val archive = installer.cachedArchive(release)
        if (installer.isInstalled(release)) return@withContext
        cacheVerifiedArchive(archive, "${release.id} ${release.version}", asset, release.sizeBytes, release.sha256)
    }

    private suspend fun cacheVerifiedArchive(
        archive: File,
        component: String,
        asset: String,
        size: Long,
        sha256: String,
        replacePartial: Boolean = false,
    ): Unit = withContext(Dispatchers.IO) {
        if (archive.exists() && (!replacePartial || archive.length() == size)) return@withContext
        // The existing installer validates this same archive again and handles extraction.
        val temporary = File.createTempFile("firebase-$asset-", ".part", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = DigestInputStream(instrumentation.context.assets.open("firebase-gpu/$asset"), digest)
                .use { input -> temporary.outputStream().use { input.copyTo(it, bufferSize = 64 * 1024) } }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            check(bytes == size && hash.equals(sha256, ignoreCase = true)) {
                "El componente $component incluido no coincide con el catálogo (bytes=$bytes, SHA-256=$hash)."
            }
            try {
                if (replacePartial) {
                    Files.move(temporary.toPath(), archive.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.move(temporary.toPath(), archive.toPath())
                }
                log("[RUNTIME-SETUP] $component desde el APK de prueba ($bytes bytes, SHA-256 verificado).")
            } catch (_: FileAlreadyExistsException) {
                log("[RUNTIME-SETUP] Se conserva el archivo de $component que ya está en caché.")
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
