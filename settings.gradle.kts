pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Rustls verifier's Android TrustManager classes, compatible with
        // rustls-platform-verifier Rust 0.7.1 (support AAR 0.2.0).
        maven {
            url = uri("https://raw.githubusercontent.com/rustls/rustls-platform-verifier/maven-archive/android-release-support/maven/")
            content { includeGroup("org.rustls") }
        }
        // libadb-android (ADB inalámbrico / pairing) se publica vía JitPack.
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "PC Runtime para Android"
include(":app")
 