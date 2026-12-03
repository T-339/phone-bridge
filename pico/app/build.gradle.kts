plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "dev.picobridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.picobridge"
        minSdk = 26
        // The Pico Neo 3 runs Android 10. Targeting 29 keeps full shared-storage access (requestLegacyExternalStorage).
        targetSdk = 29
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }

    // Same private release key as Phone Bridge (../android/keystore/release.p12); password only in the KEYSTORE_PASS secret.
    val keyPass: String? = System.getenv("KEYSTORE_PASS")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (keyPass != null) create("release") {
            storeFile = rootProject.file("../android/keystore/release.p12")
            storeType = "PKCS12"
            storePassword = keyPass
            keyAlias = "bridge"
            keyPassword = keyPass
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (keyPass != null) signingConfig = signingConfigs.getByName("release")
        }
    }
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
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
