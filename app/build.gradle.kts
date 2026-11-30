plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
    namespace = "com.bohamed.camerabackup"
    compileSdk = 36
    defaultConfig { applicationId = "com.bohamed.camerabackup"; minSdk = 30; targetSdk = 36; versionCode = 4; versionName = "1.1.2" }
    buildFeatures { compose = true }
    androidResources { localeFilters += listOf("en", "ar") }
    signingConfigs { create("release") { val path = System.getenv("CB_KEYSTORE"); if (path != null) { storeFile = file(path); storePassword = System.getenv("CB_STORE_PASSWORD"); keyAlias = "camera-backup"; keyPassword = System.getenv("CB_KEY_PASSWORD") } } }
    buildTypes { release { signingConfig = signingConfigs.getByName("release"); isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt")) } }
}
dependencies {
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3:1.3.1")
    implementation("androidx.compose.ui:ui:1.7.5")
    implementation("androidx.compose.foundation:foundation:1.7.5")
    implementation("androidx.compose.material:material-icons-core:1.7.5")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.tracing:tracing:1.2.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.8.3")
    implementation("androidx.lifecycle:lifecycle-livedata-core:2.8.3")
    testImplementation("junit:junit:4.13.2")
}
