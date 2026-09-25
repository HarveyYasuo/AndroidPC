package com.harvey.pcruntimeparaandroid

import android.content.Intent
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Flujo completo de instalación + prueba de Wine para **Firebase Test Lab**.
 *
 * Es un test **negro** con UiAutomator (no usa el reloj de frames de Compose: maneja
 * la app real, con sus propios hilos), así que no interfiere con la composición.
 * Test Lab graba **vídeo + logcat** de todo el recorrido, que es lo que necesitamos
 * para saber si Wine dibuja (`WM_ERASEBKGND`), crashea (`Fatal signal`) o se cuelga.
 *
 * gcloud (subir --timeout: por defecto son 15 min y el kit son ~545 MB):
 *   gcloud firebase test android run --type instrumentation \
 *     --app  AndroidPC-0.2.6-v8-debug.apk \
 *     --test AndroidPC-0.2.6-v8-androidTest.apk \
 *     --device model=<MODEL_ID>,version=<API>,locale=es,orientation=portrait \
 *     --timeout 30m
 */
class EnginesInstallFlowTest {

    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun log(msg: String) = Log.i("TESTLAB", msg)

    private fun tapText(text: String, timeoutMs: Long = 30_000): Boolean {
        if (!device.wait(Until.hasObject(By.text(text)), timeoutMs)) return false
        val node = device.findObject(By.text(text)) ?: return false
        node.click()
        log("tap texto: $text")
        Thread.sleep(1_500)
        return true
    }

    private fun tapTextContains(text: String, timeoutMs: Long = 30_000): Boolean {
        if (!device.wait(Until.hasObject(By.textContains(text)), timeoutMs)) return false
        val node = device.findObject(By.textContains(text)) ?: return false
        node.click()
        log("tap texto contiene: $text")
        Thread.sleep(1_500)
        return true
    }

    private fun tapDesc(desc: String, timeoutMs: Long = 30_000): Boolean {
        if (!device.wait(Until.hasObject(By.desc(desc)), timeoutMs)) return false
        val node = device.findObject(By.desc(desc)) ?: return false
        node.click()
        log("tap descripción: $desc")
        Thread.sleep(1_500)
        return true
    }

    @Test
    fun instalaRuntimeYAbreEscritorioDeWine() {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
            .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) }
        context.startActivity(launch)
        assertTrue("La app no arrancó", device.wait(Until.hasObject(By.text("Ajustes")), 60_000))
        log("app arrancada")

        // 1) Ajustes → Motores
        tapText("Ajustes")
        tapTextContains("Motores (DXVK / VKD3D)", 15_000)
        Thread.sleep(4_000)

        // 2) Chip de arquitectura: configuración automática completa. Si ya está
        //    listo, el icono cambia de descripción y no hay nada que hacer.
        if (!tapDesc("Configurar runtime", 8_000)) {
            log("el chip ya estaba listo (verde)")
            tapDesc("Listo para jugar", 3_000)
        }

        // 3) Esperar el fin de la instalación (RootFS + apt + box64 + Wine…)
        log("esperando a que termine la instalación (hasta 25 min)…")
        val termino = device.wait(Until.hasObject(By.textContains("Configuración finalizada")), 25 * 60_000)
        val detenida = !termino && device.wait(Until.hasObject(By.textContains("Instalación detenida")), 5_000)
        log("instalación terminada=$termino detenida=$detenida")
        Thread.sleep(5_000)
        tapText("Cerrar", 5_000)

        // 4) Escritorio de Wine (el que se cuelga en el móvil del tester)
        log("lanzando «Probar Wine»…")
        val wine = tapTextContains("Probar Wine", 20_000)
        log("probar wine pulsado=$wine")

        // 5) Dejar correr la sesión: el vídeo y el logcat capturan qué ocurre.
        Thread.sleep(6 * 60_000)

        // 6) Abrir el registro y comprobar que existe el botón «Copiar log» (0.2.6)
        tapDesc("Ver registro", 10_000)
        val copiar = device.wait(Until.hasObject(By.text("Copiar log")), 10_000)
        log("panel de registro con «Copiar log»=$copiar")
    }
}
