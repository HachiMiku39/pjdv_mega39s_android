plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.pjdv.android"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "28.2.13676358"

    defaultConfig {
        val sidecar = providers.gradleProperty("benchSidecar").orNull == "true"
        applicationId = if (sidecar) "org.pjdv.android.bench" else "org.pjdv.android"
        manifestPlaceholders["pjdvLabel"] = if (sidecar) "PJDV M39 Bench" else "@string/app_name"
        testInstrumentationRunner = "org.pjdv.android.qa.MaterialProbeRunner"
        minSdk = 28
        targetSdk = 35
        versionCode = 15
        versionName = "0.1.0-preview15"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild.cmake.arguments += "-DANDROID_STL=c++_static"
    }

    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("eden-core/jniLibs"))
    sourceSets.getByName("androidTest").jniLibs.srcDir(layout.buildDirectory.dir("material-test-libs"))
    buildFeatures {
        compose = true
        buildConfig = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { jniLibs.useLegacyPackaging = false }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.window:window:1.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
}

val ndkForDiagnostics = androidComponents.sdkComponents.ndkDirectory
val requireEmbeddedCore by tasks.registering {
    val core = layout.buildDirectory.file("eden-core/jniLibs/arm64-v8a/libyuzu-android.so")
    inputs.files(core)
    doLast {
        check(core.get().asFile.isFile) {
            "Build the pinned Vulkan core with tools/build_eden_core.sh before assembling PJDV."
        }
    }
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") && !it.name.contains("AndroidTest") }
    .configureEach { dependsOn(requireEmbeddedCore) }
val buildMaterialProbe by tasks.registering(Exec::class) {
    val source = rootProject.file("tests/material-pipeline/instrumentation.cpp")
    val output = layout.buildDirectory.file("material-test-libs/arm64-v8a/libpjdv_material_probe.so")
    inputs.files(source, rootProject.file("tests/sprite-pipeline/probe.hpp"), rootProject.file("tests/sprite-pipeline/draw.hpp"))
    outputs.file(output)
    doFirst {
        val toolchain = ndkForDiagnostics.get().asFile.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty()
            .map { it.resolve("bin/aarch64-linux-android28-clang++") }.first { it.isFile }
        val probeLibrary = output.get().asFile
        probeLibrary.parentFile.mkdirs()
        commandLine(toolchain, "-std=c++17", "-O2", "-fPIC", "-shared", "-static-libstdc++",
            "-Wl,-z,max-page-size=16384", source, "-lvulkan", "-o", probeLibrary)
    }
}
tasks.matching { it.name == "mergeDebugAndroidTestJniLibFolders" }.configureEach { dependsOn(buildMaterialProbe) }
