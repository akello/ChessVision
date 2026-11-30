plugins { id("com.android.application") }

android {
    namespace = "dev.chessvision.probe"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.chessvision.probe"
        minSdk = 24
        targetSdk = 35
    }
    buildTypes { getByName("release") { isMinifyEnabled = false } }
    androidResources { noCompress += "tflite" }
}

dependencies { implementation("com.google.ai.edge.litert:litert:2.4.0") }
