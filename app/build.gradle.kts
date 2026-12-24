import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signingDirectory = providers.environmentVariable("CAMWICH_SIGNING_DIR")
    .map(rootProject::file)
    .getOrElse(rootProject.file("../.signing"))
val signingFile = signingDirectory.resolve("keystore.properties")
val signing = Properties()
if (signingFile.isFile) {
    signingFile.inputStream().use(signing::load)
} else {
    logger.warn("Camwich signing properties missing. Both variants will use this machine's Android debug key.")
}

android {
    namespace = "com.mbuchoff.camwich"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.mbuchoff.camwich"
        minSdk = 35
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    val camwichKey = if (signingFile.isFile) {
        signingConfigs.create("camwich") {
            storeFile = signingDirectory.resolve(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    } else signingConfigs.getByName("debug")
    buildTypes.configureEach { signingConfig = camwichKey }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core:protocol"))
    implementation(project(":core:pairing"))
    implementation(project(":core:link"))
    implementation(project(":core:camera"))
    implementation(platform("androidx.compose:compose-bom:2025.01.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.json:json:20240303")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.01.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
