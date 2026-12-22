import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

fun propString(name: String, default: String = ""): String {
    val raw = System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: localProps.getProperty(name)?.takeIf { it.isNotBlank() }
        ?: default
    return "\"${raw.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}

android {
    namespace = "com.cornerstone.keyboard"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.cornerstone.keyboard"
        minSdk = 27
        targetSdk = 35
        versionCode = 1
        versionName = "2.0.0-alpha1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "AGENT_KEY_ENDPOINT", propString("AGENT_KEY_ENDPOINT"))
        buildConfigField("String", "AGENT_KEY_HOSTS", propString("AGENT_KEY_HOSTS"))
        buildConfigField("String", "AGENT_KEY_TOKEN", propString("AGENT_KEY_TOKEN"))
        buildConfigField("String", "AGENT_KEY_AGENT", propString("AGENT_KEY_AGENT", "kaori"))
        buildConfigField("String", "GIPHY_API_KEY", propString("GIPHY_API_KEY"))
        buildConfigField("String", "KLIPY_API_KEY", propString("KLIPY_API_KEY"))
        buildConfigField("String", "PC_DICTATION_ENDPOINT", propString("PC_DICTATION_ENDPOINT"))
        buildConfigField("String", "PC_DICTATION_HOSTS", propString("PC_DICTATION_HOSTS"))
        buildConfigField("String", "PC_DICTATION_TOKEN", propString("PC_DICTATION_TOKEN"))
    }

    signingConfigs {
        // This PC has several debug keys and Gradle picks one by environment. Android only updates an
        // app in place (keeping its settings) when the key matches, so always use the one it was installed with.
        getByName("debug") {
            val installedKey = File(System.getProperty("user.home"), ".android/debug.keystore")
            if (installedKey.exists()) storeFile = installedKey
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        // What goes on the phone. A debuggable app cannot be fully optimised by Android, which is
        // most visible in exactly this kind of UI. Signed with the same key as debug, so it updates
        // the installed keyboard in place and keeps settings and learned typing.
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += "pte"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.maxParallelForks = 4 }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.savedstate)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui.tooling.preview)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.executorch.android)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.uiautomator)
}
