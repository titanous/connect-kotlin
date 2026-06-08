plugins {
    kotlin("jvm")
}

tasks {
    compileKotlin {
        compilerOptions {
            // Generated Kotlin code for protobuf uses OptIn annotation
            freeCompilerArgs.add("-opt-in=kotlin.RequiresOptIn")
        }
    }
}

dependencies {
    api(project(":conformance:client"))
    api(project(":okhttp"))
    implementation(libs.kotlin.coroutines.core)
    implementation(libs.okio.core)
    implementation(libs.okhttp.tls)
    // ClientCompatRequest exposes com.google.protobuf.ByteString. The concrete runtime
    // (lite vs full) is provided by the consuming application module, so depend on it
    // compileOnly to avoid forcing a particular protobuf runtime onto consumers.
    compileOnly(libs.protobuf.javalite)
}
