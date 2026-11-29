import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Release signing credentials live in local.properties (gitignored, never commit them).
// When they are absent, assembleRelease still works and only produces an unsigned APK.
val localProps = Properties().apply {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.isFile) FileInputStream(propsFile).use { load(it) }
}
val releaseKeystore = rootProject.file(localProps.getProperty("RELEASE_KEYSTORE") ?: "release.keystore")
val releaseSigningReady = releaseKeystore.isFile && listOf(
    "RELEASE_KEYSTORE_PASSWORD", "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD"
).all { !localProps.getProperty(it).isNullOrBlank() }

android {
    namespace = "com.hpu.selfcammonitor"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hpu.selfcammonitor"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "2.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (releaseSigningReady) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystore
                storePassword = localProps.getProperty("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = localProps.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = localProps.getProperty("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    
    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.camera.view)
    implementation("androidx.cardview:cardview:1.0.0")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    val camerax_version = "1.3.3"
    implementation("androidx.camera:camera-core:${camerax_version}")
    implementation("androidx.camera:camera-camera2:${camerax_version}")
    implementation("androidx.camera:camera-lifecycle:${camerax_version}")
    implementation("androidx.camera:camera-view:${camerax_version}")

    // Lifecycle Service (用于让 Service 拥有 Lifecycle)
    implementation("androidx.lifecycle:lifecycle-service:2.7.0")

    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // 网络请求（用于发送报警）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("androidx.camera:camera-video:1.3.3")

    // TensorFlow Lite - YOLOv5 检测
    implementation("org.tensorflow:tensorflow-lite:2.14.0")
    implementation("org.tensorflow:tensorflow-lite-gpu:2.14.0")
    implementation("org.tensorflow:tensorflow-lite-support:0.4.4")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")

    // Guava for ListenableFuture
    implementation("com.google.guava:guava:32.1.2-android")
}