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
        versionCode = 12
        versionName = "3.2.2"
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
