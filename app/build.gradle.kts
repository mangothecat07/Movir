plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.movir"
    // compileSdk stays at the wizard's value (36.1, installed at D:\developer).
    // targetSdk is deliberately lower: 35+ switches on Android 15's forced edge-to-edge,
    // which puts the WebView under the status bar and complicates fullscreen video.
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.example.movir"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// Two dependencies, each earning its place. androidx.webkit is the sole way to inject a
// script into cross-origin iframes (addDocumentStartJavaScript) and to receive messages
// back from them (addWebMessageListener) — the player that matters runs in such an iframe.
// androidx.media is how another app is allowed to control VLC's player: VLC exports its
// PlaybackService as a MediaBrowserService, and MediaBrowserCompat is the supported client
// for it. Without this there is no legitimate way to seek someone else's playback, which is
// what the intro skip needs.
dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.media:media:1.7.0")
}
