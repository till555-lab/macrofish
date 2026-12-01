plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.macrofish.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.macrofish.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 18
        versionName = "2.2.2-beta"
    }

    signingConfigs {
        create("fixed") {
            storeFile = file("macrofish.jks")
            storePassword = "macrofish"
            keyAlias = "macrofish"
            keyPassword = "macrofish"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("fixed")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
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
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
