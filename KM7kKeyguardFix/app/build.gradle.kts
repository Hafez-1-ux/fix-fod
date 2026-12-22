plugins {
    id("com.android.application")
}

android {
    namespace = "com.km7k.keyguardfix"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.km7k.keyguardfix"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
}
