import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.chessvision.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.chessvision.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-dev"
    }

    buildFeatures { compose = true }
    androidResources { noCompress += "tflite" }
}

val verifyChessqAsset = tasks.register("verifyChessqAsset") {
    doLast {
        val model = file("src/main/assets/chessq-v2.tflite")
        if (!model.isFile) throw GradleException(
            "Missing local ChessQ model. See README.md: download the pinned model and verify its SHA-256."
        )
        val actual = MessageDigest.getInstance("SHA-256")
            .digest(model.readBytes()).joinToString("") { "%02x".format(it) }
        val expected = "a878e9c60a660fa68f5b00ccb6cd22cbbf91a0421448d0647bbce0d6e40f4cb2"
        if (actual != expected) throw GradleException("Unexpected ChessQ model SHA-256: $actual")
    }
}
tasks.named("preBuild") { dependsOn(verifyChessqAsset) }

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui-android:1.12.1")
    implementation("androidx.compose.foundation:foundation-android:1.12.1")
    implementation("androidx.compose.material3:material3-android:1.4.0")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("androidx.camera:camera-video:1.7.0")
    implementation("com.google.ai.edge.litert:litert:2.4.0")
    implementation("com.github.bhlangonijr:chesslib:1.3.7")
    testImplementation("junit:junit:4.13.2")
}
