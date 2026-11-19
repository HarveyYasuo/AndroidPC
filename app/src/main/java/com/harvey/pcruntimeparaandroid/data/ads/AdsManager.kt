package com.harvey.pcruntimeparaandroid.data.ads

import android.app.Activity
import android.content.Context
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.Lifecycle
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.appopen.AppOpenAd
import com.google.android.ump.ConsentDebugSettings
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform
import com.harvey.pcruntimeparaandroid.BuildConfig

/**
 * Anuncio **app open** con consentimiento UMP, con el mismo enfoque que GamesOG:
 *
 *  1. Se actualiza el consentimiento con UMP y, si hace falta, se muestra el
 *     formulario (UE/EEA, GDPR…).
 *  2. Solo si `canRequestAds()` es true se inicializa AdMob y se precarga el
 *     anuncio. Si el usuario no consiente, no se carga ni se muestra nada.
 *  3. Se muestra **una vez por arranque del proceso**, nunca dentro de una
 *     partida ni si la carga tardó demasiado (evita interrumpir al jugador).
 *
 * Los IDs se configuran en `ads.properties` / variables de entorno
 * (`ADMOB_APP_ID`, `ADMOB_APP_OPEN_UNIT`). Sin configurar se usan los IDs de
 * prueba oficiales de Google.
 */
object AdsManager {

    private const val TAG = "Ads"
    private const val MAX_STARTUP_DELAY_MS = 20_000L
    private const val FIREBASE_TEST_LAB_SETTING = "firebase.test.lab"

    @Volatile private var appOpenAd: AppOpenAd? = null
    @Volatile private var loading = false
    @Volatile private var initialized = false
    @Volatile private var consentRequested = false
    @Volatile private var shownThisLaunch = false
    @Volatile private var startedAt = 0L
    @Volatile private var gameActive = false
    @Volatile private var firebaseTestLab: Boolean? = null

    /** Mientras el app-open está en pantalla: la UI pinta una capa opaca de marca. */
    val adShowing = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** La app avisa cuando hay una partida en primer plano para no taparla. */
    fun setGameActive(active: Boolean) {
        gameActive = active
    }

    private fun isFirebaseTestLab(context: Context): Boolean {
        firebaseTestLab?.let { return it }
        // Test Lab sets this flag before the app process starts.
        val active = runCatching {
            Settings.System.getString(context.contentResolver, FIREBASE_TEST_LAB_SETTING) == "true"
        }.getOrDefault(false)
        firebaseTestLab = active
        return active
    }

    /** Arranca el flujo de consentimiento y precarga el anuncio inicial. */
    fun start(activity: Activity) {
        startedAt = System.currentTimeMillis()
        if (consentRequested) return
        consentRequested = true
        if (isFirebaseTestLab(activity)) {
            Log.i(TAG, "Anuncios desactivados en Firebase Test Lab")
            return
        }
        // Interruptor de diagnóstico: permite probar la app sin que el anuncio
        // tape los diálogos.
        //   adb shell settings put global androidpc_ads_disabled 1
        if (runCatching {
                Settings.Global.getInt(
                    activity.contentResolver,
                    "androidpc_ads_disabled",
                    0,
                ) == 1
            }.getOrDefault(false)
        ) {
            Log.i(TAG, "Anuncios desactivados por el interruptor de diagnóstico")
            return
        }

        val params = ConsentRequestParameters.Builder()
            .setTagForUnderAgeOfConsent(false)
            .apply {
                // En debug se fuerza el flujo EEA para poder probar el formulario.
                if (BuildConfig.DEBUG) {
                    setConsentDebugSettings(
                        ConsentDebugSettings.Builder(activity)
                            .setDebugGeography(ConsentDebugSettings.DebugGeography.DEBUG_GEOGRAPHY_EEA)
                            .build(),
                    )
                }
            }
            .build()

        val consent = UserMessagingPlatform.getConsentInformation(activity)
        consent.requestConsentInfoUpdate(
            activity,
            params,
            {
                UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) { error ->
                    if (error != null) {
                        Log.w(TAG, "Formulario de consentimiento: ${error.message}")
                    }
                    if (consent.canRequestAds()) {
                        initialize(activity)
                        load(activity)
                    } else {
                        Log.i(TAG, "Sin consentimiento de anuncios: no se carga publicidad")
                    }
                }
            },
            { error ->
                Log.w(TAG, "No se pudo actualizar el consentimiento: ${error.message}")
                // Aun sin red para UMP, si ya había consentimiento guardado se
                // puede intentar servir el anuncio.
                if (consent.canRequestAds()) {
                    initialize(activity)
                    load(activity)
                }
            },
        )
    }

    private fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        MobileAds.initialize(context) { Log.i(TAG, "AdMob inicializado") }
    }

    private fun load(context: Context) {
        if (appOpenAd != null || loading || shownThisLaunch) return
        if (BuildConfig.ADMOB_APP_OPEN_UNIT.isBlank()) return
        loading = true
        AppOpenAd.load(
            context,
            BuildConfig.ADMOB_APP_OPEN_UNIT,
            AdRequest.Builder().build(),
            object : AppOpenAd.AppOpenAdLoadCallback() {
                override fun onAdLoaded(ad: AppOpenAd) {
                    loading = false
                    appOpenAd = ad
                    Log.i(TAG, "App open cargado")
                    if (context is Activity) showIfPossible(context)
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    loading = false
                    Log.w(TAG, "App open no cargado: ${error.message}")
                }
            },
        )
    }

    /** Muestra el anuncio si ya está cargado y la app está en primer plano. */
    fun showIfPossible(activity: Activity) {
        if (shownThisLaunch || isFirebaseTestLab(activity)) return
        if (gameActive) return
        val ad = appOpenAd ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val lifecycle = (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle
        if (lifecycle == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (System.currentTimeMillis() - startedAt > MAX_STARTUP_DELAY_MS) {
            Log.i(TAG, "App open descartado: la carga tardó demasiado")
            appOpenAd = null
            return
        }
        shownThisLaunch = true
        adShowing.value = true
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                appOpenAd = null
                adShowing.value = false
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                Log.w(TAG, "App open no mostrado: ${error.message}")
                appOpenAd = null
                adShowing.value = false
            }

            override fun onAdShowedFullScreenContent() {
                adShowing.value = true
            }
        }
        runCatching { ad.show(activity) }.onFailure { e ->
            Log.w(TAG, "App open show() falló: ${e.message}")
            appOpenAd = null
            adShowing.value = false
        }
    }

    /** Llamar desde `onResume`: cubre el caso de que el anuncio llegue tarde. */
    fun onActivityResumed(activity: Activity) = showIfPossible(activity)

    /** ¿Hay que ofrecer el acceso a las opciones de privacidad? */
    fun canShowPrivacyOptions(activity: Activity): Boolean =
        !isFirebaseTestLab(activity) && UserMessagingPlatform.getConsentInformation(activity)
            .privacyOptionsRequirementStatus ==
            ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED

    /** Reabre el formulario de privacidad (obligatorio en la UE si aplica). */
    fun showPrivacyOptions(activity: Activity, onDone: (String?) -> Unit = {}) {
        if (isFirebaseTestLab(activity)) {
            onDone(null)
            return
        }
        UserMessagingPlatform.showPrivacyOptionsForm(activity) { error ->
            onDone(error?.message)
        }
    }
}
