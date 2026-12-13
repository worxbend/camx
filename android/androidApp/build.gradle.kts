import java.io.File
import java.io.StringReader
import java.util.Properties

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

// Release signing, kept outside the repository. Missing file: release stays unsigned (CI ships debug).
private val signingPathProvider = providers.environmentVariable("CAMX_SIGNING")
    .map(String::trim)
    .filter(String::isNotEmpty)
    .orElse(providers.systemProperty("user.home").map { "$it/.android/camx-release.properties" })
private val signingFileProvider = layout.file(signingPathProvider.map(::File))
private val releaseSigning = providers.fileContents(signingFileProvider).asText.orNull?.let { text ->
    parseReleaseSigning(text, signingFileProvider.get().asFile)
}

android {
    namespace = "dev.camx.remote.app"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.camx.remote"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.compileSdk.get().toInt()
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

    lint {
        checkDependencies = true
        abortOnError = true
        checkReleaseBuilds = true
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
