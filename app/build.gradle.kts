plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "br.com.cadista.ledlamp"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.com.cadista.ledlamp"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.3"
    }

    signingConfigs {
        create("projeto") {
            storeFile = file("ledlamp.keystore")
            storePassword = "ledlamp-projeto"
            keyAlias = "ledlamp"
            keyPassword = "ledlamp-projeto"
            storeType = "PKCS12"
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("projeto")
        }
        release {
            signingConfig = signingConfigs.getByName("projeto")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
