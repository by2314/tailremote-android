plugins {
    id("com.android.application")
}

android {
    namespace = "com.by2314.tailremote"
    ndkVersion = "27.0.12077973"
    compileSdk = 34
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "com.by2314.tailremote"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
