plugins {
    // AGP 9.0+ provides built-in Kotlin support.
    id("com.android.library")
}

android {
    namespace = "com.connectrpc.conformance.client.cronet.google.javalite"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    sourceSets {
        getByName("androidTest") {
            // Reuse the JVM variant's generated protos and Invoker/Helpers wiring instead
            // of duplicating generation. The JVM entry point (Main.kt) is also compiled
            // here (dead code on-device); the okhttp transport dependency below satisfies
            // its imports.
            java.srcDir("../google-javalite/src/main/kotlin")
            java.srcDir("../google-javalite/build/generated/sources/bufgen")
            kotlin.srcDir("../google-javalite/src/main/kotlin")
            kotlin.srcDir("../google-javalite/build/generated/sources/bufgen")
        }
    }
}

dependencies {
    androidTestImplementation(project(":conformance:client"))
    androidTestImplementation(project(":conformance:client:cronet-android"))
    // Brings the okhttp transport so the shared JVM Main.kt compiles; unused on-device.
    androidTestImplementation(project(":conformance:client:okhttp"))
    androidTestImplementation(project(":extensions:google-javalite"))
    androidTestImplementation(project(":cronet"))
    androidTestImplementation(libs.protobuf.javalite)
    androidTestImplementation(libs.protobuf.kotlinlite)
    androidTestImplementation(libs.kotlin.coroutines.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
