import java.security.MessageDigest
import com.android.build.api.artifact.SingleArtifact

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

android {
    namespace = "dev.chessvision.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.chessvision.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets.getByName("androidTest").assets.srcDir("schemas")
    sourceSets.getByName("androidTest").assets.srcDir("src/test/fixtures")
    sourceSets.getByName("test").resources.srcDir("src/test/fixtures")
    buildFeatures { compose = true }
    androidResources { noCompress += listOf("tflite", "onnx") }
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
        val nano = file("src/main/assets/chessq-nano-v6.onnx")
        if (!nano.isFile) throw GradleException("Missing ChessQ Nano V6. See README.md.")
        val nanoHash = MessageDigest.getInstance("SHA-256").digest(nano.readBytes()).joinToString("") { "%02x".format(it) }
        if (nanoHash != "e6633a41da9b4b8ba90abc21a43d860f05b7c232471d164a932cb92d383e86b0")
            throw GradleException("Unexpected Nano V6 model SHA-256: $nanoHash")
        val lite = file("src/main/assets/chessq-lite-v6.onnx")
        if (!lite.isFile) throw GradleException("Missing local ChessQ Lite V6. See README.md.")
        val liteHash = MessageDigest.getInstance("SHA-256").digest(lite.readBytes()).joinToString("") { "%02x".format(it) }
        if (liteHash != "b5469a816bbc0c0574c4c02da6aff95286b1e3c90cb233e4e3d8750e1eed6e51")
            throw GradleException("Unexpected Lite V6 model SHA-256: $liteHash")
    }
}
tasks.named("preBuild") { dependsOn(verifyChessqAsset) }

androidComponents.onVariants { variant ->
    val suffix = variant.name.replaceFirstChar { it.uppercase() }
    val mergedManifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val checkOffline = tasks.register("verify${suffix}OfflineManifest") {
        inputs.file(mergedManifest)
        doLast {
            val content = mergedManifest.get().asFile.readText()
            for (forbidden in listOf("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE", "ai.onnxruntime.TelemetryInitializer")) {
                if (forbidden in content) throw GradleException("Offline APK contains $forbidden")
            }
        }
    }
    tasks.matching { it.name == "assemble$suffix" }.configureEach { dependsOn(checkOffline) }
}

dependencies {
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui-android:1.12.1")
    implementation("androidx.compose.foundation:foundation-android:1.12.1")
    implementation("androidx.compose.material3:material3-android:1.4.0")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("androidx.camera:camera-video:1.7.0")
    implementation("com.google.ai.edge.litert:litert:2.4.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.30.0")
    implementation("org.opencv:opencv:4.12.0")
    implementation("com.github.bhlangonijr:chesslib:1.3.7")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
}
