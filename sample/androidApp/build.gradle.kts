plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

android {
    namespace = "org.meshtastic.mqtt.sample"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    compileSdkMinor = libs.versions.android.compileSdkMinor.get().toInt()

    defaultConfig {
        applicationId = "org.meshtastic.mqtt.sample"
        // Sample targets API 26+ so we can ship adaptive launcher icons without
        // legacy raster fallbacks. The library itself still supports minSdk 24.
        minSdk = 26
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        // Version is derived from git tags by the root build script.
        // versionCode is derived from semver: MAJOR*10000 + MINOR*100 + PATCH.
        val semver = project.version.toString()
        val (major, minor, patch) = semver.substringBefore('-').split('.').map(String::toInt)
        versionCode = (major * 10000 + minor * 100 + patch).coerceAtLeast(1)
        versionName = semver
    }
}

dependencies {
    implementation(project(":sample"))
    implementation(libs.androidx.activity.compose)
}

// Opt-in Compose compiler metrics + stability reports for the Android host.
if (providers.gradleProperty("enableComposeMetrics").orNull.toBoolean()) {
    composeCompiler {
        metricsDestination = layout.buildDirectory.dir("compose-metrics")
        reportsDestination = layout.buildDirectory.dir("compose-reports")
    }
}
