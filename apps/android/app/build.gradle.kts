import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing material stays outside version control. Environment
// variables win over the untracked apps/android/keystore.properties.
val keystore = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

fun setting(env: String, key: String): String? =
    providers.environmentVariable(env).orNull?.takeIf { it.isNotEmpty() }
        ?: keystore.getProperty(key)?.takeIf { it.isNotEmpty() }

val signingStore = setting("EASY_TRANSMIT_KEYSTORE", "storeFile")

android {
    namespace = "io.easytransmit.android"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "io.easytransmit.android"
        minSdk = 26
        targetSdk = 37
        versionCode = setting("EASY_TRANSMIT_BUILD", "versionCode")?.toInt() ?: 15
        versionName = setting("EASY_TRANSMIT_VERSION", "versionName") ?: "0.6.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    if (signingStore != null) {
        signingConfigs.create("release") {
            fun required(env: String, key: String) = requireNotNull(setting(env, key)) {
                "缺少签名配置 $env（或 keystore.properties 中的 $key）"
            }
            storeFile = rootProject.file(signingStore)
            storePassword = required("EASY_TRANSMIT_KEYSTORE_PASSWORD", "storePassword")
            keyAlias = required("EASY_TRANSMIT_KEY_ALIAS", "keyAlias")
            keyPassword = setting("EASY_TRANSMIT_KEY_PASSWORD", "keyPassword") ?: storePassword
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        // For testing on real phones: debuggable and unshrunk, but signed with
        // the release key so it installs over, and under, release builds.
        create("preview") {
            initWith(getByName("debug"))
            matchingFallbacks += "debug"
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.named("main") {
        kotlin.srcDir(rootProject.file("../../target/bindings/uniffi/easy_transmit_ffi"))
        jniLibs.srcDir(rootProject.file("../../target/android/jniLibs"))
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.11.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    testImplementation("junit:junit:4.13.2")
}
