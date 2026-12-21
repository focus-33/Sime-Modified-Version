import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

// Release signing can be supplied either by keystore.properties (local builds)
// or by GitHub Actions secrets (CI builds).
val releaseKeystoreBase64 = System.getenv("SIME_RELEASE_KEYSTORE_BASE64")?.trim()
val releaseStoreFile = if (!releaseKeystoreBase64.isNullOrEmpty()) {
    val decodedKeystore = Base64.getDecoder().decode(releaseKeystoreBase64)
    val generatedKeystore = rootProject.layout.buildDirectory
        .file("signing/release-keystore.jks").get().asFile
    generatedKeystore.parentFile.mkdirs()
    generatedKeystore.writeBytes(decodedKeystore)
    generatedKeystore
} else {
    val storeFilePath = System.getenv("SIME_RELEASE_KEYSTORE_FILE")
        ?: keystoreProperties.getProperty("storeFile")
    storeFilePath?.let { file(it) }
}

val releaseStorePassword = System.getenv("SIME_RELEASE_STORE_PASSWORD")
    ?: keystoreProperties.getProperty("storePassword")
val releaseKeyAlias = System.getenv("SIME_RELEASE_KEY_ALIAS")
    ?: keystoreProperties.getProperty("keyAlias")
val releaseKeyPassword = System.getenv("SIME_RELEASE_KEY_PASSWORD")
    ?: keystoreProperties.getProperty("keyPassword")

val releaseSigningConfigured =
    releaseStoreFile?.isFile == true &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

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

    signingConfigs {
        create("release") {
            if (releaseSigningConfigured) {
                storeFile = requireNotNull(releaseStoreFile)
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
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
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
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
    implementation("androidx.core:core:1.15.0")
}

// Do not let a Release task silently produce an unsigned APK.
gradle.taskGraph.whenReady {
    val releaseTasks = allTasks.filter { task ->
        task.name.contains("Release") &&
            (task.name.startsWith("assemble") ||
                task.name.startsWith("bundle") ||
                task.name.startsWith("package"))
    }
    if (releaseTasks.isNotEmpty()) {
        check(releaseSigningConfigured) {
            "Release signing is not configured. Provide SIME_RELEASE_KEYSTORE_BASE64, " +
                "SIME_RELEASE_STORE_PASSWORD, SIME_RELEASE_KEY_ALIAS and " +
                "SIME_RELEASE_KEY_PASSWORD, or configure all four values in " +
                "keystore.properties (storeFile, storePassword, keyAlias, keyPassword)."
        }
    }
}
