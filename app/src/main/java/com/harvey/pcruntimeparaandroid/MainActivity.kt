package com.harvey.pcruntimeparaandroid

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.harvey.pcruntimeparaandroid.ui.common.BrandSplash
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import com.harvey.pcruntimeparaandroid.data.ads.AdsManager
import com.harvey.pcruntimeparaandroid.ui.AppRoot

class MainActivity : ComponentActivity() {

    private val appUpdateManager: AppUpdateManager by lazy { AppUpdateManagerFactory.create(this) }

    @Volatile
    private var checkingUpdate = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // La app es inmersiva también antes de Android 15. El helper de Activity
        // 1.10.1 configura colores de barras y SHORT_EDGES internamente; aquí
        // solo necesitamos distribuir el contenido y ocultar las barras.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        applyFullscreen()
        val container = (application as PCLauncherApplication).container
        setContent {
            // El app-open de AdMob se muestra en una activity translúcida: si la
            // biblioteca sigue debajo se ve "a través" del anuncio. Mientras el
            // anuncio está en pantalla se pinta un fondo opaco de marca.
            val adShowing by AdsManager.adShowing.collectAsState()
            Box(Modifier.fillMaxSize()) {
                AppRoot(container = container)
                if (adShowing) BrandSplash()
            }
        }
        AdsManager.start(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    override fun onResume() {
        super.onResume()
        // El anuncio puede terminar de cargar después del arranque: se muestra
        // en la primera reanudación si sigue dentro de la ventana de inicio.
        AdsManager.onActivityResumed(this)
        // Comprueba actualizaciones al volver a la app (incluye reanudar una
        // actualización obligatoria interrumpida). Si el usuario cancela una
        // actualización obligatoria, al volver se relanza: es persistente.
        checkForAppUpdate()
    }

    /**
     * Actualizaciones vía **Play In-App Updates**:
     *  - `IMMEDIATE` = obligatoria (el usuario no puede seguir sin actualizar).
     *  - si Play no permite el modo inmediato, se degrada a `FLEXIBLE`.
     *
     * Solo actúa si la app se instaló desde Play; en instalaciones locales
     * (sideload/debug) no hay información de actualización y no hace nada.
     */
    private fun checkForAppUpdate() {
        if (checkingUpdate) return
        checkingUpdate = true
        appUpdateManager.appUpdateInfo
            .addOnSuccessListener { info ->
                checkingUpdate = false
                val availability = info.updateAvailability()
                val pending = availability == UpdateAvailability.UPDATE_AVAILABLE ||
                    availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
                if (!pending) return@addOnSuccessListener
                val type = if (info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)) {
                    AppUpdateType.IMMEDIATE
                } else {
                    AppUpdateType.FLEXIBLE
                }
                @Suppress("DEPRECATION")
                runCatching {
                    appUpdateManager.startUpdateFlowForResult(
                        info,
                        type,
                        this,
                        REQUEST_APP_UPDATE,
                    )
                }.onFailure { checkingUpdate = false }
            }
            .addOnFailureListener { checkingUpdate = false }
    }

    @Deprecated("startUpdateFlowForResult usa onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_APP_UPDATE && resultCode != RESULT_OK) {
            // Canceló la actualización: onResume volverá a comprobarla y relanzarla
            // mientras siga habiendo versión pendiente (comportamiento obligatorio).
            checkingUpdate = false
        }
    }

    /**
     * Fullscreen tipo consola con barras transitorias por gesto. Compose protege
     * los controles con WindowInsets.safeDrawing (barras, cutout y teclado).
     */
    private fun applyFullscreen() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    companion object {
        private const val REQUEST_APP_UPDATE = 1001
    }
}
