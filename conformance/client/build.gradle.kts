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
    // The conformance core is driver-agnostic: it depends on the library contracts
    // (HTTPClientInterface, ProtocolClient) but NOT on any concrete HTTP driver.
    // Driver specifics live behind the ConformanceTransport seam (see the
    // :conformance:client:okhttp and Cronet transports).
    api(project(":library"))
    implementation(libs.kotlin.coroutines.core)
    implementation(libs.protobuf.javalite)
    implementation(libs.okio.core)
}
