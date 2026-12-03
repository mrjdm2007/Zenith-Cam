plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.zenith.camera"
    compileSdk = 34
    defaultConfig { applicationId = "com.zenith.camera"; minSdk = 29; targetSdk = 34; versionCode = 1; versionName = "0.3-phase2b" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
