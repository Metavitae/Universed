plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.metavitae.universed"
    compileSdk = 34
    defaultConfig {
        // Universed: "Find the word!" (Kithe). 0.1 = one phone, pass-and-play, Google AR phones (the 8T)
        applicationId = "com.metavitae.universed"
        minSdk = 29
        targetSdk = 34
        versionCode = 10
        versionName = "0.4.3"
    }
    // Test-only key (not a release key) kept in the repo so every CI build installs over the last one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("universed-debug.jks")
            storePassword = "android"
            keyAlias = "universed"
            keyPassword = "android"
        }
    }
    buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("debug") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    // the phrase bank and the fonts are read as they are
    androidResources { noCompress += listOf("ttf", "tsv", "ogg") }
}

dependencies {
    implementation("com.google.ar:core:1.44.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
}
