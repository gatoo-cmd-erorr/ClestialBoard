plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.clestial.keyboard"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.clestial.keyboard"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            val keystoreEnv = System.getenv("KEYSTORE_FILE")
            if (!keystoreEnv.isNullOrEmpty()) {
                val directFile = file(keystoreEnv)
                storeFile = if (directFile.exists()) directFile else file("../$keystoreEnv")
            } else if (file("celestial-release.jks").exists()) {
                storeFile = file("celestial-release.jks")
            }
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "celestial123"
            keyAlias = System.getenv("KEY_ALIAS") ?: "celestial"
            keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD") ?: "celestial123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
    implementation("com.google.android.material:material:1.12.0")

    // Terjemahan di perangkat (ML Kit): model bahasa diunduh manual dari layar Paket Unduhan.
    implementation("com.google.mlkit:translate:17.0.3")

    // OCR Teks di perangkat (ML Kit): mengenali teks soal dari kotak seleksi layar
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // OkHttp untuk API Lisensi & Validasi Enterprise
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // EncryptedSharedPreferences untuk penyimpanan token lisensi aman
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    testImplementation("junit:junit:4.13.2")
}
