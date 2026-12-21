plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.wuwaaccelerator"
    compileSdk {
        version = release(36)
    }
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.example.wuwaaccelerator"
        minSdk = 29
        targetSdk = 36
        versionCode = 16
        versionName = "1.0.6-a55-zerofg"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // Keep the production ARM64 ABI and add x86_64 for the hosted Android emulator.
            // This lets CI execute the real native-backed app instead of failing at install time.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20")
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_PLATFORM=android-29")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        aidl = true
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)

    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}


// The pinned upstream ZeroFG donor is kept as a clean submodule. Apply the
// audited A55-specific native hardening overlay before any CMake configure
// task so Android Studio and CI build the same patched source.
val zeroFgPatchScript = rootProject.file("tools/patch_zero_fg.py")
val zeroFgLifecyclePatchScript = rootProject.file("tools/patch_zero_fg_lifecycle.py")
val zeroFgSubmodule = rootProject.file("third_party/zeroFG-Android")
val zeroFgPython = providers.gradleProperty("pythonExecutable").orElse(
    if (System.getProperty("os.name").lowercase().contains("win")) "python" else "python3"
)

val applyZeroFgHardening by tasks.registering(Exec::class) {
    group = "build"
    description = "Apply the pinned A55 ZeroFG native hardening overlay."
    inputs.file(zeroFgPatchScript)
    inputs.property("zeroFgDonorCommit", "866025de4823af4fa0106a2b8e0836ae33273cda")
    outputs.upToDateWhen { false }
    commandLine(
        zeroFgPython.get(),
        zeroFgPatchScript.absolutePath,
        "--submodule",
        zeroFgSubmodule.absolutePath
    )
}

val applyZeroFgLifecycleHardening by tasks.registering(Exec::class) {
    group = "build"
    description = "Apply the pinned A55 ZeroFG async capture and shutdown hardening."
    dependsOn(applyZeroFgHardening)
    inputs.file(zeroFgLifecyclePatchScript)
    inputs.property("zeroFgDonorCommit", "866025de4823af4fa0106a2b8e0836ae33273cda")
    outputs.upToDateWhen { false }
    commandLine(
        zeroFgPython.get(),
        zeroFgLifecyclePatchScript.absolutePath,
        "--submodule",
        zeroFgSubmodule.absolutePath
    )
}

tasks.register<Exec>("verifyZeroFgHardening") {
    group = "verification"
    description = "Apply and verify all pinned ZeroFG A55 hardening patches."
    dependsOn(applyZeroFgLifecycleHardening)
    commandLine(
        zeroFgPython.get(),
        zeroFgLifecyclePatchScript.absolutePath,
        "--submodule",
        zeroFgSubmodule.absolutePath,
        "--verify"
    )
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(applyZeroFgLifecycleHardening)
    }
}
