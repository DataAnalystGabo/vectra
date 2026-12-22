import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// La clave vive en secrets.properties (raíz del proyecto), que git ignora.
val mapsApiKey: String = providers
    .fileContents(rootProject.layout.projectDirectory.file("secrets.properties"))
    .asText
    .map { text -> Properties().apply { load(text.reader()) }.getProperty("MAPS_API_KEY").orEmpty().trim() }
    .getOrElse("")

android {
    namespace = "com.vectra.app"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.vectra.app"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        manifestPlaceholders["MAPS_API_KEY"] = mapsApiKey

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        // Variante para el equipo dedicado: mismo código y misma firma que debug,
        // pero no depurable, para que Android la ejecute compilada y arranque más rápido.
        create("ride") {
            initWith(getByName("debug"))
            isDebuggable = false
            matchingFallbacks += listOf("debug")
        }
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.jna) {
        artifact { type = "aar" }
    }
    implementation(libs.vosk.android) {
        artifact { type = "aar" }
    }
    implementation(libs.google.navigation)
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}