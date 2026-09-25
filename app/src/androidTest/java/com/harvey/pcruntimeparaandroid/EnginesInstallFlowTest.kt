package com.harvey.pcruntimeparaandroid

import android.util.Log
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import org.junit.Rule
import org.junit.Test

/**
 * Flujo de instalación + prueba de Wine para **Firebase Test Lab** (o local).
 *
 * Hace lo que no puede el Robo test: abrir Motores, lanzar la configuración
 * automática (chip de arquitectura) y esperar a que termine, para luego lanzar
 * el escritorio de Wine. Test Lab guarda **vídeo + logcat** de todo el flujo, que
 * es lo que necesitamos para saber si Wine llega a dibujar o se cuelga/crashea.
 *
 * Ejecutar en Test Lab:
 *   gcloud firebase test android run --type instrumentation \
 *     --app app-debug.apk --test app-debug-androidTest.apk \
 *     --device model=a15,version=35,locale=es,orientation=portrait \
 *     --timeout 30m --no-auto-google-login
 *
 * Tiempos: el kit son ~545 MB; por eso las esperas son largas y el timeout se
 * sube a 30 min.
 */
class EnginesInstallFlowTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private fun log(msg: String) = Log.i("TESTLAB", msg)

    /** Pulsa el primer nodo que exista de [texts] (algunos textos se repiten). */
    private fun clickAnyText(vararg texts: String): Boolean {
        for (t in texts) {
            val nodes = rule.onAllNodesWithText(t)
            if (nodes.fetchSemanticsNodes().isNotEmpty()) {
                log("tap texto: $t")
                nodes.onFirst().performClick()
                rule.waitForIdle()
                return true
            }
        }
        return false
    }

    private fun clickAnyDescription(vararg descriptions: String): Boolean {
        for (d in descriptions) {
            val nodes = rule.onAllNodesWithContentDescription(d)
            if (nodes.fetchSemanticsNodes().isNotEmpty()) {
                log("tap desc: $d")
                nodes.onFirst().performClick()
                rule.waitForIdle()
                return true
            }
        }
        return false
    }

    /** Espera a que aparezca cualquiera de [texts], con timeout configurable. */
    private fun waitForAnyText(texts: List<String>, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (texts.any { rule.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }) return true
            Thread.sleep(2_000)
        }
        return false
    }

    @Test
    fun instalaRuntimeYAbreEscritorioDeWine() {
        rule.waitForIdle()
        log("arrancada la app")

        // 1) Pestaña Ajustes (la del menú inferior) → fila "Motores".
        clickAnyText("Ajustes")
        Thread.sleep(1_500)
        val enMotores = clickAnyText("Motores (DXVK / VKD3D)", "Motores")
        log("en Motores: $enMotores")
        Thread.sleep(3_000)

        // 2) Chip de arquitectura: lanza la configuración automática completa.
        //    Si ya está listo, no hace nada (el icono cambia de descripción).
        clickAnyDescription("Configurar runtime", "Listo para jugar")

        // 3) Esperar a que termine la instalación (RootFS + apt + box64 + Wine…).
        log("esperando a que termine la instalación (hasta 25 min)…")
        val termino = waitForAnyText(
            listOf("Configuración finalizada", "Todo listo.", "Instalación detenida"),
            timeoutMs = 25 * 60_000,
        )
        log("instalación terminada (o detenida): $termino")
        Thread.sleep(5_000)
        clickAnyText("Cerrar", "Listo")   // cerrar el panel de progreso si sigue abierto
        Thread.sleep(2_000)

        // 4) Prueba del escritorio de Wine (el que se cuelga en el móvil del tester).
        log("lanzando «Probar Wine»…")
        val wine = clickAnyText("Probar Wine", "Probar Wine (escritorio)")
        log("probar wine pulsado: $wine")

        // 5) Esperar a que arranque (Xvfb + wineboot + wineserver). El vídeo y el
        //    logcat de Test Lab capturan lo que pase aquí.
        Thread.sleep(6 * 60_000)
        log("fin de la espera de Wine")

        // 6) Si hay sesión en marcha, comprobar que existe el panel de registro
        //    (en 0.2.6 trae el botón «Copiar log»).
        clickAnyDescription("Ver registro", "Ver juego")
        Thread.sleep(3_000)
        val tieneCopiar = rule.onAllNodesWithText("Copiar log").fetchSemanticsNodes().isNotEmpty()
        log("panel de registro con boton Copiar log: $tieneCopiar")
        rule.waitForIdle()
    }
}
