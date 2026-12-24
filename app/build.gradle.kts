plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val repo = System.getenv("GITHUB_REPOSITORY") ?: ""
val numeroVersion = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val versionSrPlex = rootProject.file("version-srplex.txt").readText().trim()

android {
    namespace = "cl.srplex.fotos"
    compileSdk = 34

    defaultConfig {
        applicationId = "cl.srplex.fotos"
        minSdk = 21
        targetSdk = 34
        versionCode = numeroVersion
        // Versión visible común a Sr. Plex En Vivo, Fotos y Cámaras: se sube junta en las tres (archivo version-srplex.txt).
        // El número interno (versionCode) sigue siendo la compilación de GitHub.
        versionName = versionSrPlex
        buildConfigField("String", "VERSION_SRPLEX", "\"$versionSrPlex\"")
        buildConfigField("int", "BASE_V2", "36")
        buildConfigField("String", "REPO", "\"$repo\"")
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    signingConfigs {
        create("casa") {
            storeFile = rootProject.file("firma/casa.jks")
            storePassword = "camarascasa"
            keyAlias = "camarascasa"
            keyPassword = "camarascasa"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("casa")
        }
    }

    buildFeatures { buildConfig = true }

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
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("org.videolan.android:libvlc-all:3.5.1")
}
