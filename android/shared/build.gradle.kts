import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.kotlin.serialization)
}

lint {
    abortOnError = true
}

kotlin {
    android {
        namespace = "dev.camx.remote.shared"
        compileSdk = libs.versions.compileSdk.get().toInt()
        minSdk = libs.versions.minSdk.get().toInt()
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        withHostTest {} // run commonTest on the Android classpath too
    }
    // Plain JVM target so the protocol tests run fast without Android.
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            // Keep JVM stdlib resolution at JDK 17 so newer host JDK APIs cannot leak into Android API 26 code.
            freeCompilerArgs.add("-Xjdk-release=17")
        }
    }

    sourceSets {
        commonMain.dependencies {
            // Exposed in the public API (StateFlow, HttpClient).
            api(libs.kotlinx.coroutines.core)
            api(libs.ktor.client.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
        }
    }
}
