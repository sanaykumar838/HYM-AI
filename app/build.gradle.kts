plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hym.ai"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hym.ai"
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "3.3.0"
    }

    signingConfigs {
        val ksFile = rootProject.file("hym-signing-key.jks")
        if (ksFile.exists()) {
            create("hymFixed") {
                storeFile = ksFile
                storeType = "PKCS12"
                storePassword = System.getenv("HYM_KS_PASS")?.ifBlank { "HymAi2027" } ?: "HymAi2027"
                keyAlias = "hymai"
                keyPassword = System.getenv("HYM_KS_PASS")?.ifBlank { "HymAi2027" } ?: "HymAi2027"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            val fixed = signingConfigs.findByName("hymFixed")
            if (fixed != null) {
                signingConfig = fixed
            }
        }
        getByName("release") {
            isMinifyEnabled = false
            val fixed = signingConfigs.findByName("hymFixed")
            if (fixed != null) {
                signingConfig = fixed
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
