plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseKeystore: String? = System.getenv("PARANOID_KEYSTORE")
val uploadKeystore: String? = System.getenv("PARANOID_UPLOAD_KEYSTORE")

android {
    namespace = "app.paranoid"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.paranoid"
        minSdk = 29
        targetSdk = 36
        versionCode = 23
        versionName = "1.3.9"
    }

    signingConfigs {
        create("release") {
            if (releaseKeystore != null) {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("PARANOID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PARANOID_KEY_ALIAS")
                keyPassword = System.getenv("PARANOID_KEY_PASSWORD")
            }
        }
        create("upload") {
            if (uploadKeystore != null) {
                storeFile = file(uploadKeystore)
                storePassword = System.getenv("PARANOID_UPLOAD_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PARANOID_UPLOAD_KEY_ALIAS")
                keyPassword = System.getenv("PARANOID_UPLOAD_KEY_PASSWORD")
            }
        }
    }

    flavorDimensions += "store"
    productFlavors {
        create("full") {
            dimension = "store"
            buildConfigField("boolean", "DONATION", "true")
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
        }
        create("play") {
            dimension = "store"
            buildConfigField("boolean", "DONATION", "false")
            if (uploadKeystore != null) signingConfig = signingConfigs.getByName("upload")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
}

dependencies {
    implementation(project(":core"))

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
