plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// En GitHub Actions se conoce el repositorio, y la app descarga la lista de cámaras desde ahí.
val repo = System.getenv("GITHUB_REPOSITORY") ?: ""
val urlLista = if (repo.isNotEmpty()) "https://raw.githubusercontent.com/$repo/main/lista/camaras.json" else ""
val urlMundo = if (repo.isNotEmpty()) "https://raw.githubusercontent.com/$repo/main/lista/mundo.json" else ""
val numeroVersion = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val versionSrPlex = rootProject.file("version-srplex.txt").readText().trim()

android {
    namespace = "cl.camaras.envivo"
    compileSdk = 34

    defaultConfig {
        applicationId = "cl.camaras.envivo"
        minSdk = 21
        targetSdk = 34
        versionCode = numeroVersion
        // Versión visible común a Sr. Plex En Vivo, Fotos y Cámaras: se sube junta en las tres (archivo version-srplex.txt).
        // El número interno (versionCode) sigue siendo la compilación de GitHub.
        versionName = versionSrPlex
        buildConfigField("String", "VERSION_SRPLEX", "\"$versionSrPlex\"")
        buildConfigField("int", "BASE_V2", "230")
        // Casi todos los Android TV usan ARM; así la APK pesa la mitad.
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        buildConfigField("String", "URL_LISTA", "\"$urlLista\"")
        buildConfigField("String", "URL_MUNDO", "\"$urlMundo\"")
        buildConfigField("String", "REPO", "\"$repo\"")
    }

    signingConfigs {
        create("personal") {
            storeFile = rootProject.file("firma/personal.jks")
            storePassword = "chileenvivo"
            keyAlias = "chileenvivo"
            keyPassword = "chileenvivo"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("personal")
        }
    }

    buildFeatures { buildConfig = true }

    sourceSets["main"].assets.srcDirs("src/main/assets", "../lista")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-datasource:1.4.1")
    implementation("androidx.annotation:annotation-experimental:1.4.1")
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.webkit:webkit:1.12.1")
}
