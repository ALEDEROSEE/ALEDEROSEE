import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// En GitHub Actions cada build sube el número de versión, así el APK nuevo se instala encima del anterior.
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

// Llave de firma propia (opcional). El workflow la crea desde los secretos del repo; nunca se sube al repositorio.
val releaseKeystore = file("jarvis.keystore")

android {
    namespace = "com.alederosee.jarvis"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.alederosee.jarvis"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
    }

    signingConfigs {
        if (releaseKeystore.exists()) {
            create("jarvis") {
                storeFile = releaseKeystore
                storePassword = System.getenv("JARVIS_KEYSTORE_PASSWORD").orEmpty()
                keyAlias = System.getenv("JARVIS_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "jarvis"
                keyPassword = System.getenv("JARVIS_KEYSTORE_PASSWORD").orEmpty()
            }
        }
    }

    // "estandar" se instala desde el teléfono. "completa" además lee los mensajes, pero Google Play
    // Protect bloquea instalarla desde el navegador, así que se instala desde la PC con adb.
    flavorDimensions += "mensajes"
    productFlavors {
        create("estandar") {
            dimension = "mensajes"
            isDefault = true
        }
        create("completa") {
            dimension = "mensajes"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseKeystore.exists()) {
                signingConfigs.getByName("jarvis")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/INDEX.LIST",
                "/META-INF/*LICENSE*",
                "/META-INF/*NOTICE*",
                "/META-INF/versions/**",
                "/META-INF/*.md",
                "/META-INF/*.txt",
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // SDK oficial de Claude (opcional en tiempo de uso: solo se llama si pones tu clave en la app).
    implementation("com.anthropic:anthropic-java:3.16.0")
}
