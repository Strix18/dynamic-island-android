plugins {
    id("com.android.application")
}

android {
    namespace = "dev.island"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.island.personal"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Personal sideload build: sign with the local debug key so it installs straight away.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
}
