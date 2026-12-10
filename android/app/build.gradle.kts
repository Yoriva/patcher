plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}
base {
    archivesName.set("yoriva")
}
val signingStoreFile = rootProject.file("debug/patcher-release.p12")
val copyDebugKeystores = tasks.register<Copy>("copyDebugKeystores") {
    from(rootProject.file("debug"))
    into(file("src/main/assets/keystore"))
    include("*.pem", "*.p12")
}
val copyDebugP12 = tasks.register<Copy>("copyDebugP12") {
    from(rootProject.file("debug/patcher-release.p12"))
    into(file("src/main/assets/keystore"))
    rename { "debug.p12" }
}
tasks.named("preBuild") {
    dependsOn(copyDebugKeystores, copyDebugP12)
}
android {
    namespace = "com.yoriva"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.yoriva"
        minSdk = 28
        targetSdk = 36
        versionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 11700
        versionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.17.0"
        vectorDrawables { useSupportLibrary = true }
    }
    signingConfigs {
        create("release") {
            storeFile = signingStoreFile
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs {
            useLegacyPackaging = true
            // No keepDebugSymbols: AGP strips .debug_* / .symtab from .so files.
            // The bundled amxxpc libraries otherwise carry ~5 MB of debug info
            // (from the statically linked libc++) in every APK.
        }
    }
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
dependencies {
    implementation(project(":patcherlib"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation(platform("androidx.compose:compose-bom:2024.09.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.4")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.navigation:navigation-compose:2.8.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
}