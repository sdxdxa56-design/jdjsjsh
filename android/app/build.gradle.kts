plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseStorePath = System.getenv("NASAQDECK_KEYSTORE_PATH")
val releaseStorePass = System.getenv("NASAQDECK_KEYSTORE_PASS")
val releaseKeyAlias = System.getenv("NASAQDECK_KEY_ALIAS")
val releaseKeyPass = System.getenv("NASAQDECK_KEY_PASS")
val hasCustomReleaseKeystore =
    !releaseStorePath.isNullOrBlank() &&
        !releaseStorePass.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPass.isNullOrBlank() &&
        file(releaseStorePath).exists()

android {
    namespace = "app.nasaqdeck.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.nasaqdeck.android"
        minSdk = 21
        targetSdk = 35
        versionCode = 10023
        versionName = "1.9.10"

        multiDexEnabled = true
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }

        // Removable temporary diagnostics flag (set to false or delete diagnostics/ when requested)
        buildConfigField("boolean", "TEMP_DIAGNOSTICS_ENABLED", "true")
        buildConfigField("String", "DEFAULT_MODULE", "\"all\"")
        buildConfigField("boolean", "IS_PRO_EDITION", "false")
    }

    flavorDimensions += "edition"
    productFlavors {
        create("full") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.android"
            resValue("string", "app_name", "نَسَق دِك | NasaqDeck")
            buildConfigField("String", "DEFAULT_MODULE", "\"all\"")
            buildConfigField("boolean", "IS_PRO_EDITION", "false")
        }
        create("pro") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.android"
            resValue("string", "app_name", "نَسَق دِك | NasaqDeck")
            buildConfigField("String", "DEFAULT_MODULE", "\"all\"")
            buildConfigField("boolean", "IS_PRO_EDITION", "true")
        }
        create("timer") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.timer"
            resValue("string", "app_name", "مؤقت نَسَق العائم")
            buildConfigField("String", "DEFAULT_MODULE", "\"timer\"")
        }
        create("pdf") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.pdf"
            resValue("string", "app_name", "قارئ نَسَق العربي")
            buildConfigField("String", "DEFAULT_MODULE", "\"pdf\"")
        }
        create("scanner") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.scanner"
            resValue("string", "app_name", "ماسح نَسَق المباشر")
            buildConfigField("String", "DEFAULT_MODULE", "\"scanner\"")
        }
        create("tasks") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.tasks"
            resValue("string", "app_name", "منبه مهام نَسَق")
            buildConfigField("String", "DEFAULT_MODULE", "\"tasks\"")
        }
        create("mikrotik") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.mikrotik"
            resValue("string", "app_name", "عارض مايكروتك نَسَق")
            buildConfigField("String", "DEFAULT_MODULE", "\"mikrotik\"")
        }
        create("admin") {
            dimension = "edition"
            applicationId = "app.nasaqdeck.admin"
            resValue("string", "app_name", "إدارة نَسَق دِك | NasaqAdmin")
            buildConfigField("String", "DEFAULT_MODULE", "\"admin\"")
        }
    }

    signingConfigs {
        if (hasCustomReleaseKeystore) {
            create("release") {
                storeFile = file(releaseStorePath!!)
                storePassword = releaseStorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasCustomReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*"
            )
        }
    }
}

dependencies {
    implementation("androidx.multidex:multidex:2.0.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // 1. Video Player (Media3 ExoPlayer) & Gallery (Coil)
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("io.coil-kt:coil-compose:2.7.0")

    // 3. Zero-Save Live Camera Scanner (CameraX + ML Kit OCR)
    implementation("androidx.camera:camera-core:1.4.0")
    implementation("androidx.camera:camera-camera2:1.4.0")
    implementation("androidx.camera:camera-lifecycle:1.4.0")
    implementation("androidx.camera:camera-view:1.4.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // 4. Screenshot Auto-Delete Background Scheduler
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // 6. Offline PDF Book Text Extraction + Offline Arabic OCR (Tesseract 5)
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Firebase SDK (BoM 33.16.0 preserves minSdk 21 compatibility across Android 5.0 - 15)
    implementation(platform("com.google.firebase:firebase-bom:33.16.0"))
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.firebase:firebase-config")
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.android.gms:play-services-auth:21.3.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
    tasks.configureEach {
        if (
            name.endsWith("GoogleServices") &&
            !name.equals("processFullReleaseGoogleServices", ignoreCase = true) &&
            !name.equals("processProReleaseGoogleServices", ignoreCase = true)
        ) {
            enabled = false
        }
    }
}
