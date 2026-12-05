plugins {
    alias(libs.plugins.android.library)
}

// GPU rendering layer: EGL/GLES 3.0 preview renderer, GLSL shader graph, offscreen
// photo processor, MediaCodec video/Live-Photo encoders, gyro EIS and the Vulkan stub.
android {
    namespace = "com.littlekenzy.lumencam.rendering"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:domain"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
