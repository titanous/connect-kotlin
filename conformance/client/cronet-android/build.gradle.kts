plugins {
    // AGP 9.0+ provides built-in Kotlin support.
    id("com.android.library")
}

android {
    namespace = "com.connectrpc.conformance.client.cronet"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

dependencies {
    api(project(":conformance:client"))
    api(project(":cronet"))
    implementation(libs.kotlin.coroutines.core)
    // ClientCompatRequest exposes com.google.protobuf types; the concrete runtime is
    // provided by the consuming variant test module.
    compileOnly(libs.protobuf.javalite)
}
