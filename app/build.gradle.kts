plugins {
    id("com.android.application")
}

android {
    namespace = "com.leanhome.mirror"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.leanhome.mirror"
        minSdk = 28
        targetSdk = 35
        versionCode = 13
        versionName = "3.3.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
