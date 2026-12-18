plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.proxyadmin"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.proxyadmin"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        val firebaseDbUrl = ((project.findProperty("FIREBASE_DB_URL") as String?)
            ?: System.getenv("FIREBASE_DB_URL") ?: "")
            .trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        val firebaseApiKey = ((project.findProperty("FIREBASE_API_KEY") as String?)
            ?: System.getenv("FIREBASE_API_KEY") ?: "")
            .trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")

        buildConfigField("String", "FIREBASE_DB_URL", "\"$firebaseDbUrl\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"$firebaseApiKey\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            isDebuggable = true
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
}
