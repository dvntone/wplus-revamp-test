import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    // Applied conditionally below: the plugin fails the build when
    // app/google-services.json is absent, and that file is user-supplied
    // (not committed). Firebase sync is optional — see KNOWN_ISSUES KI-W008.
    alias(libs.plugins.google.services) apply false
}

// The plugin also accepts per-variant files (src/<variant>/google-services.json).
val hasGoogleServicesJson = file("google-services.json").exists() ||
    fileTree("src") { include("**/google-services.json") }.files.isNotEmpty()
if (hasGoogleServicesJson) {
    apply(plugin = "com.google.gms.google-services")
} else {
    logger.lifecycle("google-services.json not found – building without Firebase config (sync disabled)")
}

android {
    namespace = "com.wscanplus.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wscanplus.android"
        minSdk = 29
        targetSdk = 35
        // CI sets -PversionCode / -PversionName at build time; fall back to
        // the hardcoded values for local development builds.
        versionCode = (project.findProperty("versionCode") as? String)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as? String) ?: "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Release signing: configure via keystore.properties (not committed to VCS).
            // See REQUIRED_SETUP.md §1.1 for the required format.
            val keystoreFile = rootProject.file("keystore.properties")
            if (keystoreFile.exists()) {
                val keystoreProps = Properties().apply {
                    load(keystoreFile.inputStream())
                }
                signingConfig = signingConfigs.create("release") {
                    // Relative to the repo root, next to keystore.properties. Plain file()
                    // would resolve against app/, where CI never writes the keystore.
                    storeFile = rootProject.file(keystoreProps["storeFile"] as String)
                    storePassword = keystoreProps["storePassword"] as String
                    keyAlias = keystoreProps["keyAlias"] as String
                    keyPassword = keystoreProps["keyPassword"] as String
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    constraints {
        implementation(libs.androidx.fragment) {
            because("Firebase pulls in fragment 1.1.0, which breaks ActivityResult APIs and fails lintVitalRelease")
        }
    }

    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.navigation.compose)
    debugImplementation(libs.compose.ui.tooling)

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Shizuku
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // Firebase
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.database.ktx)
    implementation(libs.firebase.auth.ktx)

    // Networking
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.okhttp.logging)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Tests
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.json)
}
