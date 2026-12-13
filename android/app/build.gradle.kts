plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.paila.bridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.paila.bridge"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    // Stable signing key so CI builds update an installed (Device-Owner) PAILA in place.
    // Set PAILA_SIGNING_KEYSTORE + PAILA_SIGNING_PASSWORD (CI: GitHub secrets); otherwise the
    // local default debug key is used.
    val signingKeystore = System.getenv("PAILA_SIGNING_KEYSTORE")?.takeIf { it.isNotBlank() }?.let(::file)
    val signingPassword = System.getenv("PAILA_SIGNING_PASSWORD")?.takeIf { it.isNotBlank() }
    val pailaSigning = if (signingKeystore != null && signingKeystore.exists() && signingPassword != null) {
        signingConfigs.create("paila") {
            storeFile = signingKeystore
            storePassword = signingPassword
            keyAlias = System.getenv("PAILA_SIGNING_ALIAS")?.takeIf { it.isNotBlank() } ?: "paila"
            keyPassword = signingPassword
        }
    } else {
        null
    }

    buildTypes {
        debug {
            if (pailaSigning != null) signingConfig = pailaSigning
        }
        release {
            isMinifyEnabled = false
            if (pailaSigning != null) signingConfig = pailaSigning
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":bridge-core")) {
        // Android framework ships org.json at runtime; avoid duplicate class packaging in DEX.
        exclude(group = "org.json", module = "json")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
