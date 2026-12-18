plugins {
    id("com.android.application")
    id("org.jlleitschuh.gradle.ktlint")
}
android {
    namespace = "com.plugfs.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.plugfs.android"
        testInstrumentationRunner = "com.plugfs.android.StorageSmoke"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    buildFeatures { buildConfig = true }
    buildTypes { release { } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { abortOnError = true }
}
dependencies { testImplementation("junit:junit:4.13.2") }
