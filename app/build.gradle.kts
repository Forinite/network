plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}
android {
    namespace = "com.network.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.network.app"
        minSdk = 26
        targetSdk = 34
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }       // Python for Android supports these on Python 3.11
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = run
        versionName = "1.$run"
    }
    signingConfigs {
        create("main") {
            storeFile = file("network.jks"); storePassword = "network123"
            keyAlias = "network"; keyPassword = "network123"
        }
    }
    buildTypes { release { signingConfig = signingConfigs.getByName("main"); isMinifyEnabled = false } }
    buildFeatures { compose = true }
    lint { checkReleaseBuilds = false }
    androidResources { noCompress += listOf("onnx") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
// The video downloader (src/main/python/dl.py). The newest tools are fetched while the app is being built and packed inside it, and the app can
// fetch newer ones for itself later. --no-deps because some packages these ones list have no Android version; dl.py stands in for what
// pytubefix only imports, and the other dependencies are listed by hand. yt-dlp-ejs holds the scripts that solve YouTube's checks.
chaquopy {
        defaultConfig {
            version = "3.11"
            pip {
                options("--no-deps")
                install("yt-dlp")
                install("yt-dlp-ejs")
                install("pytubefix")
                install("gallery-dl")
                install("instaloader")
                install("requests")
                install("urllib3")
                install("certifi")
                install("idna")
                install("charset-normalizer")
            }
        }
    }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.google.android.gms:play-services-nearby:19.3.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")      // one-tap "turn on location" dialog
    // background remover: people model (bundled, fast) and the general u2netp model already in assets
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
    implementation("androidx.webkit:webkit:1.12.1")                         // internet sharing: browser traffic goes through the shared link
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
