plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "dev.phonebridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.phonebridge"
        minSdk = 30
        targetSdk = 34
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }

    // Release key: keystore/release.p12, locked with a long random password that exists only in the
    // KEYSTORE_PASS GitHub secret. Without it there is no release build (never fall back to a public key).
    val keyPass: String? = System.getenv("KEYSTORE_PASS")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (keyPass != null) create("release") {
            storeFile = rootProject.file("keystore/release.p12")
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
