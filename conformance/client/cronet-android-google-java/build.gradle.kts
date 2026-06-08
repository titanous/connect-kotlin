plugins {
    // AGP 9.0+ provides built-in Kotlin support.
    id("com.android.library")
}

android {
    namespace = "com.connectrpc.conformance.client.cronet.google.java"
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
            java.srcDir("../google-java/src/main/kotlin")
            java.srcDir("../google-java/build/generated/sources/bufgen")
            kotlin.srcDir("../google-java/src/main/kotlin")
            kotlin.srcDir("../google-java/build/generated/sources/bufgen")
        }
    }
}

// The google-java variant uses the full protobuf-java runtime. Cronet (via cronet-shared)
// transitively pulls protobuf-javalite, which collides with full protobuf at dex time.
// Full protobuf-java is a superset that satisfies Cronet's lite usage, so exclude javalite
// from every configuration in this module.
configurations.configureEach {
    exclude(group = "com.google.protobuf", module = "protobuf-javalite")
}

dependencies {
    androidTestImplementation(project(":conformance:client")) {
        exclude(group = "com.google.protobuf", module = "protobuf-javalite")
    }
    androidTestImplementation(project(":conformance:client:cronet-android")) {
        exclude(group = "com.google.protobuf", module = "protobuf-javalite")
    }
    // Brings the okhttp transport so the shared JVM Main.kt compiles; unused on-device.
    androidTestImplementation(project(":conformance:client:okhttp")) {
        exclude(group = "com.google.protobuf", module = "protobuf-javalite")
    }
    androidTestImplementation(project(":extensions:google-java"))
    androidTestImplementation(project(":cronet"))
    androidTestImplementation(libs.protobuf.java)
    androidTestImplementation(libs.protobuf.kotlin)
    androidTestImplementation(libs.kotlin.coroutines.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
