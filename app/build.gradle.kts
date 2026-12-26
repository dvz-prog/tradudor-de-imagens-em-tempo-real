import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.legenda.ptbr"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.legenda.ptbr"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // O modelo não fica versionado no git (é grande); cada build baixa a
    // versão oficial do whisper.cpp e empacota como asset do app.
    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets", layout.buildDirectory.dir("generatedAssets").get().asFile.path)
        }
    }
}

val whisperModelName = "ggml-tiny.en.bin"
val downloadWhisperModel by tasks.registering {
    val outDir = layout.buildDirectory.dir("generatedAssets/models")
    val outFile = outDir.map { it.file(whisperModelName) }
    outputs.file(outFile)
    doLast {
        val dest = outFile.get().asFile
        dest.parentFile.mkdirs()
        if (!dest.exists() || dest.length() < 1_000_000L) {
            val url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$whisperModelName"
            logger.lifecycle("Baixando modelo whisper de $url")
            URI(url).toURL().openStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            logger.lifecycle("Modelo whisper já presente em $dest, pulando download")
        }
    }
}

tasks.matching { it.name == "mergeDebugAssets" || it.name == "mergeReleaseAssets" }
    .configureEach { dependsOn(downloadWhisperModel) }

dependencies {
    implementation(project(":whispercpplib"))
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("com.google.android.material:material:1.11.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
