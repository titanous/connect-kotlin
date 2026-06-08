import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

plugins {
    // AGP 9.0+ provides built-in Kotlin support, so the kotlin-android plugin is not applied.
    id("com.android.library")
    id("org.jetbrains.dokka")
    id("com.vanniktech.maven.publish.base")
}

android {
    namespace = "com.connectrpc.cronet"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

kotlin {
    compilerOptions.allWarningsAsErrors.set(true)
}

dependencies {
    api(project(":library"))
    api(libs.cronet.play)
    implementation(libs.kotlin.coroutines.core)
    // Bridges Play Services' Task<Void> from CronetProviderInstaller.installProvider() to a coroutine.
    implementation(libs.kotlin.coroutines.play.services)

    testImplementation(libs.junit)
    testImplementation(libs.assertj)
    testImplementation(libs.kotlin.coroutines.test)
}

mavenPublishing {
    configure(
        AndroidSingleVariantLibrary("release", sourcesJar = true, publishJavadocJar = true),
    )
}

// Workaround for overriding the published library name to "connect-kotlin-cronet".
// Otherwise, the plugin will take the module name. The Android publication is created
// lazily (in afterEvaluate), so configureEach is used to override it once it exists.
extensions.getByType<PublishingExtension>().apply {
    publications.withType<MavenPublication>().configureEach {
        artifactId = "connect-kotlin-cronet"
    }
}
