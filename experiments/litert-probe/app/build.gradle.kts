plugins { id("com.android.application") }

android {
    namespace = "dev.chessvision.probe"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.chessvision.probe"
        minSdk = 24
        targetSdk = 35
    }
    buildTypes { getByName("release") { isMinifyEnabled = false } }
    androidResources { noCompress += "tflite" }
}

dependencies {
    implementation("com.google.ai.edge.litert:litert:2.4.0")
    implementation("androidx.activity:activity:1.10.1")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("androidx.camera:camera-video:1.7.0")
}
