plugins {
    kotlin("jvm")
    application
}

application {
    mainClass.set("com.connectrpc.conformance.bridge.MainKt")
}

tasks {
    compileKotlin {
        compilerOptions {
            // Generated Kotlin code for protobuf uses RequiresOptIn annotation
            freeCompilerArgs.add("-opt-in=kotlin.RequiresOptIn")
        }
    }
    jar {
        manifest {
            attributes(mapOf("Main-Class" to application.mainClass.get()))
        }
        from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) }) {
            exclude("META-INF/**/*")
        }
    }
}

sourceSets {
    main {
        java {
            srcDir("build/generated/sources/bufgen")
        }
    }
}

dependencies {
    // The bridge only decodes ClientCompatRequest.host/port, so the lite runtime suffices.
    implementation(libs.protobuf.javalite)

    testImplementation(libs.junit)
    testImplementation(libs.assertj)
}
