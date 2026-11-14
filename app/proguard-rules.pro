# Reglas de R8 para AndroidPC (release minificada).
#
# Objetivo: activar la ofuscación/shrink que Play exige (aviso de
# "optimización del código DEX") sin romper nada de lo que se resuelve por
# reflexión o por nombre.

# Metadatos que necesitan kotlinx.serialization, Room y Compose.
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations

# --- kotlinx.serialization -------------------------------------------------
# Serializadores generados ($$serializer) y sus Companion.
-keepclassmembers class **$$serializer {
    *** descriptor;
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class * {
    *** Companion;
}

# --- Enums ----------------------------------------------------------------
# Se persisten por NOMBRE (layoutJson de controles, ajustes, perfiles). Si R8
# renombra las constantes, los datos ya guardados dejarían de leerse.
-keepclassmembers enum * {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# --- Room -----------------------------------------------------------------
# Room genera <Base>_Impl y la localiza por nombre.
-keep class * extends androidx.room.RoomDatabase {
    public static ** INSTANCE;
}
-keepclassmembers class * extends androidx.room.RoomDatabase {
    <init>(...);
}
-dontwarn androidx.room.paging.**

# --- Modelos y códec de controles ----------------------------------------
# El layout se guarda como JSON y se decodifica con kotlinx; se mantienen los
# nombres públicos de los modelos para no invalidar layouts existentes.
-keep class com.harvey.pcruntimeparaandroid.data.controls.** {
    <fields>;
}

# --- zstd-jni -------------------------------------------------------------
# Su JNI localiza campos por nombre (GetFieldID); R8 los renombraba y ART
# abortaba al extraer los .tzst (box64 y rootfs de Winlator) → cierre de la app.
-keep class com.github.luben.zstd.** { *; }

# --- Librerías que pueden faltar en tiempo de compilación ----------------
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn kotlinx.coroutines.debug.**

# Steam Lite JNI: the Rust library exports exact Java symbol names.
# Renaming this class or its native methods would break release/benchmark.
-keep class com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteBridge {
    native <methods>;
}

# Native vault calls these exact Java methods by name through JNI.
# Keep the class and three methods stable under R8 in Benchmark/Release.
-keep class com.harvey.pcruntimeparaandroid.data.steamlite.SteamLiteSessionVault {
    public boolean save(java.lang.String, java.lang.String);
    public java.lang.String[] restore();
    public boolean clear();
}

# rustls-platform-verifier uses JNI/classloader lookup; keep verifier in minified builds.
-keep, includedescriptorclasses class org.rustls.platformverifier.** { *; }
