import java.util.Properties

// Drivetek Connect versions: one Drivetek number shared by all the apps (desktop, macOS, iOS,
// Android), released together, plus the upstream Android client release (fosrl/android) this
// branch is rebased on. Shown as "1.0 - 0.12.0"; the server is sent the upstream version, which
// its version checks know. Version code: major × 10000 + minor × 100 (+ 1, 2… for extra test
// builds).
val drivetekVersion = "1.7"
val upstreamVersion = "0.12.0"

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "sa.drivetek.connect"
    compileSdk = 36

    defaultConfig {
        applicationId = "sa.drivetek.connect"
        minSdk = 24
        targetSdk = 36
        versionCode = 10701 // test build 1 of 1.7: Share VPN via Tethering (pushed to Feather 19 Dec 2026)
        versionName = "1.7.1"
        buildConfigField("String", "UPSTREAM_VERSION", "\"$upstreamVersion\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The Drivetek Connect release key lives outside the repo. Without the
    // properties file the release build stays unsigned, as upstream.
    val keystoreProps = Properties().apply {
        val path = (findProperty("drivetekKeystoreProperties") as String?)
            ?: "${System.getProperty("user.home")}/.config/drivetek-connect/keystore.properties"
        file(path).takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }
    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
        viewBinding = true
        aidl = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":tunnel"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    // OkHttp
    implementation(libs.okhttp)

    // Kotlinx Serialization
    implementation(libs.kotlinx.serialization.json)

    // Security Crypto for encrypted storage
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.preference)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.biometric.ktx.v140alpha02)

    // Shizuku: runs the tethering helper as the shell user (rootless)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
