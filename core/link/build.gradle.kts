plugins {
    id("com.android.library")
    kotlin("android")
}
android {
    namespace = "com.mbuchoff.camwich.link"
    compileSdk = 36
    defaultConfig { minSdk = 35 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(project(":core:protocol"))
    testImplementation(kotlin("test-junit"))
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}

dependencies {
    implementation(project(":core:pairing"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
