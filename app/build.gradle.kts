import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.google.services)
}

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localPropertiesFile.inputStream().use { localProperties.load(it) }
}
val stadiaApiKey = localProperties.getProperty("STADIA_MAPS_API_KEY") ?: "YOUR_STADIA_MAPS_API_KEY"
val sosWorkerBaseUrl = localProperties.getProperty("SOS_WORKER_BASE_URL") ?: "https://emergency-sos-worker.workers.dev"

android {
    namespace = "com.example.emergencysoscommunicationapp"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.emergencysoscommunicationapp"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner =
            "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "STADIA_MAPS_API_KEY", "\"$stadiaApiKey\"")
        buildConfigField("String", "SOS_WORKER_BASE_URL", "\"$sosWorkerBaseUrl\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        buildConfig = true
    }
}


dependencies {

    implementation(platform(libs.firebase.bom))
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    implementation(libs.firebase.auth)
    implementation(libs.firebase.database)
    implementation(libs.firebase.messaging)
    implementation(libs.firebase.storage)
    implementation(libs.play.services.location)
    implementation(libs.gson)
    implementation(libs.androidx.recyclerview)

    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}