plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

android {
    namespace = "com.amgai.core"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.amgai.core"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val ksPath = System.getenv("AMGAI_KEYSTORE_PATH") ?: project.findProperty("AMGAI_KEYSTORE_PATH")?.toString()
        if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("AMGAI_KEYSTORE_PASS") ?: project.findProperty("AMGAI_KEYSTORE_PASS")?.toString() ?: ""
                keyAlias = System.getenv("AMGAI_KEY_ALIAS") ?: project.findProperty("AMGAI_KEY_ALIAS")?.toString() ?: "amgai"
                keyPassword = System.getenv("AMGAI_KEY_PASS") ?: project.findProperty("AMGAI_KEY_PASS")?.toString() ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            // Use the Firebase-registered application ID for debug builds too.
            // A separate .debug package would require registering another Firebase Android app.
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

    buildFeatures {
        viewBinding = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(project(":ai-core"))
    implementation(project(":game-core"))
    implementation(project(":evolution-core"))
    implementation(project(":dev-engine"))

    implementation("androidx.core:core-ktx:1.13.1")
    // Bundled Latin OCR model: available immediately and usable without a model download.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")

    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-auth-ktx")
    implementation("com.google.firebase:firebase-firestore-ktx")

    testImplementation("junit:junit:4.13.2")
    // Provide a real org.json implementation in local JVM tests (Android stubs throw "not mocked").
    testImplementation("org.json:json:20240303")
}
