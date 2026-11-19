import java.io.File
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

val firebaseInstrumentation = providers.gradleProperty("androidpcFirebaseTest").orNull == "true"

// Firma release: lee keystore.properties (ignorado por git) o variables de
// entorno. Una compilación para Google Play NUNCA usa una clave de depuración.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val releaseStorePath: String? =
    keystoreProps.getProperty("storeFile") ?: System.getenv("KEYSTORE_FILE")
val releaseStorePassword: String? =
    keystoreProps.getProperty("storePassword") ?: System.getenv("KEYSTORE_PASSWORD")
val releaseKeyAlias: String? =
    keystoreProps.getProperty("keyAlias") ?: System.getenv("KEY_ALIAS")
val releaseKeyPassword: String? =
    keystoreProps.getProperty("keyPassword") ?: System.getenv("KEY_PASSWORD")
val resolvedReleaseStoreFile = releaseStorePath?.takeIf { it.isNotBlank() }?.let { path ->
    val configured = File(path)
    if (configured.isAbsolute) configured else rootProject.file(path)
}
val hasReleaseKeystore = resolvedReleaseStoreFile?.isFile == true &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

// Anuncios (AdMob): IDs en `ads.properties` (ignorado por git) o variables de
// entorno. Si no hay datos, se usan los IDs de PRUEBA de Google, que muestran
// anuncios de test y no generan tráfico inválido.
// Se lee con `providers.fileContents` para que Gradle invalide la caché de
// configuración cuando cambien los IDs.
val adsText = providers.fileContents(
    rootProject.layout.projectDirectory.file("ads.properties"),
).asText
fun adSetting(key: String, env: String, fallback: String): String {
    val text = runCatching { adsText.get() }.getOrDefault("")
    if (text.isNotBlank()) {
        val props = Properties()
        runCatching { props.load(text.reader()) }
        props.getProperty(key)?.takeIf { it.isNotBlank() }?.let { return it }
    }
    providers.environmentVariable(env).orNull?.takeIf { it.isNotBlank() }?.let { return it }
    return fallback
}
val admobAppId = adSetting(
    "admobAppId",
    "ADMOB_APP_ID",
    "ca-app-pub-3940256099942544~3347511713",
)
val admobAppOpenUnit = adSetting(
    "admobAppOpenUnit",
    "ADMOB_APP_OPEN_UNIT",
    "ca-app-pub-3940256099942544/9257395921",
)

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

// Claves locales NO versionadas (ver .gitignore): fichero `deepseek.properties`
// o variables de entorno con el mismo nombre. Nunca van escritas en el código.
val deepseekFile = rootProject.layout.projectDirectory.file("deepseek.properties")
val deepseekText = providers.fileContents(deepseekFile).asText

fun deepseekSecret(name: String): String {
    providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }?.let { return it }
    val text = runCatching { deepseekText.get() }.getOrDefault("")
    if (text.isBlank()) return ""
    val props = Properties()
    props.load(text.reader())
    return props.getProperty(name) ?: ""
}

android {
    namespace = "com.harvey.pcruntimeparaandroid"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        // Id público en Play. El `namespace` (paquete del código) se mantiene
        // para no mover todas las fuentes.
        applicationId = "com.harvey.androidpc"
        // minSdk 26: el runtime usa java.nio.file / Process.isAlive (API 26).
        minSdk = 26
        // targetSdk 36 (Play). El bloqueo SELinux de Android 10+ (untrusted_app_29+)
        // sobre `execute` de app_data_file se resolvió con: (1) los binarios nativos
        // (PRoot/Box64/Xvfb) empaquetados en jniLibs y bindeados a /usr/bin, y
        // (2) Wine 10.10 recompilado (fallback anónimo en virtual.c). Ver docs.
        targetSdk = 36
        // Candidata unificada: mismo applicationId e instalaciones Steam Lite existentes.
        versionCode = 23
        versionName = "0.8.0-rc7"
        // No distribuir secretos de proveedor IA en DEX/BuildConfig.
        // Sin clave, EngineAdvisor usa la recomendación local (sin peticiones).
        buildConfigField("String", "DEEPSEEK_API_KEY", "\"\"")
        buildConfigField(
            "String",
            "DEEPSEEK_BASE_URL",
            "\"${deepseekSecret("DEEPSEEK_BASE_URL").ifBlank { "https://api.deepseek.com" }}\"",
        )
        buildConfigField(
            "String",
            "DEEPSEEK_MODEL",
            "\"${deepseekSecret("DEEPSEEK_MODEL").ifBlank { "deepseek-chat" }}\"",
        )
        // App ID de AdMob para el manifiesto y unidad del anuncio "app open".
        manifestPlaceholders["admobAppId"] = admobAppId
        buildConfigField("String", "ADMOB_APP_OPEN_UNIT", "\"$admobAppOpenUnit\"")

        testInstrumentationRunner = if (firebaseInstrumentation) {
            "com.harvey.pcruntimeparaandroid.FirebaseGraphicsRunner"
        } else {
            "androidx.test.runner.AndroidJUnitRunner"
        }

        // El runtime (RootFS/PRoot/Box64/Wine/Xvfb) es arm64: el APK/AAB debe ser
        // solo arm64-v8a para que Play no lo sirva a dispositivos x86/32-bit,
        // donde no funcionaría.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    if (firebaseInstrumentation) {
        testBuildType = "qa"
        providers.gradleProperty("androidpcFirebaseGpuAssets").orNull?.let { path ->
            val assetsDir = file(path)
            require(listOf("libvulkan_freedreno.so", "libxcb-keysyms.so.1", "rootfs.bin").all {
                assetsDir.resolve("firebase-gpu/$it").isFile
            }) {
                "Ejecuta scripts/prepare-firebase-gpu-assets.ps1 para preparar los assets de Firebase."
            }
            sourceSets.getByName("androidTest").assets.directories.add(assetsDir.path)
        }
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = resolvedReleaseStoreFile!!
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            // Las pruebas Debug conservan el identificador de desarrollo previo.
            applicationIdSuffix = ".debug"
            // Solo para desarrollo local: NUNCA incluir la clave en Release/Benchmark.
            buildConfigField("String", "DEEPSEEK_API_KEY", "\"${deepseekSecret("DEEPSEEK_API_KEY")}\"")
        }
        release {
            // Fail closed: jamás firmar un lanzamiento público con debug.
            // El script build-androidpc-unified-release.ps1 exige keystore y
            // verifica la firma del AAB antes de considerarlo publicable.
            signingConfig = if (hasReleaseKeystore) signingConfigs.getByName("release") else null
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        create("qa") {
            // APK-only diagnostic builds with the same applicationId/signing as
            // local Release, but without slow R8 minification/resource shrink.
            // Never upload this test variant to Google Play.
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (hasReleaseKeystore) signingConfigs.getByName("release") else null
            isDebuggable = false
            matchingFallbacks += listOf("release", "debug")
        }
        create("benchmark") {
            // Same optimized code path as release, but safe to install over
            // com.harvey.androidpc.debug: same package, same debug signing key.
            // Keep versionCode unchanged so adb install -r preserves app data.
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("String", "DEEPSEEK_API_KEY", "\"\"")
            isDebuggable = false
            // Dependencies which only publish release/debug variants can resolve.
            matchingFallbacks += listOf("release", "debug")
        }
    }
    // Native Android Vulkan probe is small, incremental, ARM64-only.
    // Built into APK QA; not a new distribution artifact or a PanVK driver.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    constraints {
        // play-services-ads-api 25.5.0 trae HSDP 2.0.1. Se fija HSDP 2.2.0,
        // última versión publicada, que corrige un fallo de HsdpShimActivity;
        // aún conserva SHORT_EDGES en su ruta para Android 9–14.
        implementation(libs.play.hsdp)
    }
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)
    implementation(libs.apache.commons.compress)
    implementation(libs.xz)
    // zstd-jni es JNI nativo; en Android se consume el AAR oficial con .so por ABI.
    implementation(libs.zstd.jni) {
        artifact {
            type = "aar"
        }
    }

    implementation(libs.io.coil.compose)
    // QR bitmap only: no embedded Chromium or WebView for Steam Lite login.
    implementation("com.google.zxing:core:3.5.4")
    // Paired Java/Kotlin TrustManager classes for Rust verifier 0.7.1.
    // Required for Steamroom TLS on Android; do not bypass certificate checks.
    implementation("org.rustls:rustls-platform-verifier:0.2.0")

    // libadb/conscrypt retirados: su función (ADB inalámbrico) se eliminó de la
    // app y sus .so no aportaban nada (y conscrypt no estaba alineado a 16 KB).
    implementation(libs.bouncycastle.bcpkix)

    // Actualizaciones dentro de la app (obligatorias/opcionales) vía Play.
    implementation(libs.play.app.update)
    // Anuncios: AdMob (app open) + User Messaging Platform (consentimiento).
    implementation(libs.play.services.ads)
    implementation(libs.user.messaging.platform)
    // play:app-update-ktx arrastra androidx.fragment 1.1.0 (Play lo marca como
    // desactualizado). Forzamos una versión moderna.
    constraints {
        implementation("androidx.fragment:fragment:1.8.5") {
            because("Play Console marca fragment 1.1.0 como desactualizado")
        }
    }

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
