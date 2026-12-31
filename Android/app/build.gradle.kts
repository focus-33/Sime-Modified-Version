plugins {
    id("com.android.application")
}

android {
    namespace = "com.shiyu.sime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shiyu.sime"
        minSdk = 24
        targetSdk = 35
        versionCode = 68
        versionName = "0.16.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments(
                    "-DSIME_NCNN_SOURCE_DIR=${rootProject.layout.buildDirectory.get().asFile}/ncnn-20260526"
                )
            }
        }
    }

    // Fixed, publicly known debug key (Android/debug.keystore, password "android").
    // The same key is used for every build, so a new APK can be installed over the
    // previous one. It is NOT a secret: do not use it to publish to an app store.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            // Use Release optimization for native C++ even in debug APK
            externalNativeBuild {
                cmake {
                    arguments("-DCMAKE_BUILD_TYPE=Release")
                }
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/jni/CMakeLists.txt")
            version = "3.22.1+"
        }
    }

    ndkVersion = "30.0.14904198"
}

dependencies {
    constraints {
        // Kotlin 1.8 merged the JDK 7/8 extensions into kotlin-stdlib.
        // Keep legacy transitive requests on the matching compatibility artifacts.
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22")
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
    }

    implementation("androidx.core:core:1.15.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
}
