plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Counted so each CI build has a strictly higher versionCode for in-place upgrades.
fun gitCommitCount(): Int = try {
    val process = ProcessBuilder("git", "rev-list", "--count", "HEAD").directory(rootDir).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
    if (process.waitFor() == 0) (output.toIntOrNull() ?: 1).coerceAtLeast(1) else 1
} catch (_: Exception) {
    1
}

val appVersionCode = gitCommitCount()

android {
    namespace = "io.paila.tolino"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.paila.tolino"
        minSdk = 27
        targetSdk = 34
        versionCode = appVersionCode
        versionName = "0.1.$appVersionCode"
    }

    // Stable signing key so CI builds update an installed PAILA Tolino Reader in place.
    // Set PAILA_SIGNING_KEYSTORE + PAILA_SIGNING_PASSWORD (CI: GitHub secrets); otherwise the
    // local default debug key is used.
    val signingKeystoreRaw = System.getenv("PAILA_SIGNING_KEYSTORE")?.trim()?.takeIf { it.isNotEmpty() }
    val signingPassword = System.getenv("PAILA_SIGNING_PASSWORD")?.takeIf { it.isNotBlank() }
    val pailaSigning = if (signingKeystoreRaw != null) {
        val candidate = File(signingKeystoreRaw)
        val signingKeystore = when {
            candidate.isAbsolute -> candidate
            candidate.exists() -> candidate
            rootProject.file(signingKeystoreRaw).exists() -> rootProject.file(signingKeystoreRaw)
            rootProject.projectDir.parentFile?.resolve(signingKeystoreRaw)?.exists() == true ->
                rootProject.projectDir.parentFile.resolve(signingKeystoreRaw)
            else -> file(signingKeystoreRaw)
        }
        if (!signingKeystore.isFile) {
            throw GradleException("PAILA_SIGNING_KEYSTORE does not exist: ${signingKeystore.path}")
        }
        if (signingPassword == null) {
            throw GradleException("PAILA_SIGNING_PASSWORD must be set when PAILA_SIGNING_KEYSTORE is configured")
        }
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
    implementation(project(":usage-core"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
