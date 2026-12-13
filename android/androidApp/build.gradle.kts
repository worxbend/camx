import java.io.File
import java.io.StringReader
import java.util.Properties
import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

private data class ReleaseSigning(
    val storeFile: File,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
)

private fun parseReleaseSigning(propertiesText: String, propertiesFile: File): ReleaseSigning {
    val properties = Properties().apply { load(StringReader(propertiesText)) }
    fun required(key: String): String =
        checkNotNull(properties.getProperty(key)?.takeIf(String::isNotBlank)) {
            "Missing or blank '$key' in release signing file: ${propertiesFile.path}"
        }
    val rawStoreFile = File(required("storeFile"))
    val resolvedStoreFile = if (rawStoreFile.isAbsolute) {
        rawStoreFile
    } else {
        propertiesFile.parentFile?.resolve(rawStoreFile) ?: rawStoreFile
    }
    return ReleaseSigning(
        storeFile = resolvedStoreFile,
        storePassword = required("storePassword"),
        keyAlias = required("keyAlias"),
        keyPassword = required("keyPassword"),
    )
}

// Keep release credentials outside the repo; fail fast on explicit CAMX_SIGNING, stay unsigned if optional default is absent.
private fun loadReleaseSigning(): ReleaseSigning? {
    val explicitSigningPath = providers.environmentVariable("CAMX_SIGNING")
        .map(String::trim)
        .filter(String::isNotEmpty)
        .orNull
    if (explicitSigningPath != null) {
        val candidate = File(explicitSigningPath)
        val signingFile = if (candidate.isAbsolute) {
            candidate
        } else {
            layout.settingsDirectory.asFile.resolve(candidate)
        }
        val propertiesText = providers.fileContents(layout.file(providers.provider { signingFile })).asText.orNull
            ?: throw GradleException("CAMX_SIGNING points to a missing or unreadable file: ${signingFile.path}")
        return parseReleaseSigning(propertiesText, signingFile)
    }
    val defaultFile = layout.file(
        providers.systemProperty("user.home").map { File(it, ".android/camx-release.properties") },
    )
    val propertiesText = providers.fileContents(defaultFile).asText.orNull ?: return null
    return parseReleaseSigning(propertiesText, defaultFile.get().asFile)
}

private val releaseSigning = loadReleaseSigning()

android {
    namespace = "dev.camx.remote.app"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.camx.remote"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 2
        versionName = "0.8.0"
    }

    if (releaseSigning != null) {
        signingConfigs.create("release") {
            storeFile = releaseSigning.storeFile
            storePassword = releaseSigning.storePassword
            keyAlias = releaseSigning.keyAlias
            keyPassword = releaseSigning.keyPassword
        }
    }

    buildTypes {
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    packaging {
        resources {
            // Drop JVM-only coroutine debug probe and GraalVM native-image metadata unused on Android.
            excludes += setOf(
                "DebugProbesKt.bin",
                "META-INF/native-image/**",
            )
        }
    }

    lint {
        checkDependencies = true
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = true
        // Keep pinned dependency/AGP upgrade advisories non-blocking while failing on code/Compose/a11y warnings.
        informational += setOf("AndroidGradlePluginVersion", "GradleDependency")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("stability_config.conf"))
}

dependencies {
    implementation(project(":shared"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.datastore.preferences)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
