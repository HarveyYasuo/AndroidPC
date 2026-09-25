import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Firma release: lee keystore.properties (ignorado por git) o variables de
// entorno. Si no hay datos válidos, cae a la clave de debug para no romper el
// build local.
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
val hasReleaseKeystore = !releaseStorePath.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    file(releaseStorePath).exists()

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
        versionCode = 8
        versionName = "0.2.6"

        // Recomendador de motores con DeepSeek: una sola llamada por dispositivo.
        // La clave vive en `deepseek.properties` (no versionado) o en el entorno.
        buildConfigField("String", "DEEPSEEK_API_KEY", "\"${deepseekSecret("DEEPSEEK_API_KEY")}\"")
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

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // El runtime (RootFS/PRoot/Box64/Wine/Xvfb) es arm64: el APK/AAB debe ser
        // solo arm64-v8a para que Play no lo sirva a dispositivos x86/32-bit,
        // donde no funcionaría.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            // Id propio para poder instalar en paralelo a la versión de Play
            // (firmada por Google, no sobrescribible por sideload).
            applicationIdSuffix = ".debug"
        }
        release {
            // Con keystore propia (`keystore.properties`) firma con ella; si no,
            // cae a la clave de debug para poder instalar y medir en local.
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            isMinifyEnabled = false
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

    // libadb/conscrypt retirados: su función (ADB inalámbrico) se eliminó de la
    // app y sus .so no aportaban nada (y conscrypt no estaba alineado a 16 KB).
    implementation(libs.bouncycastle.bcpkix)

    // Actualizaciones dentro de la app (obligatorias/opcionales) vía Play.
    implementation(libs.play.app.update)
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
