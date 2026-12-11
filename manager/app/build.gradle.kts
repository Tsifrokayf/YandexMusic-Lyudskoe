plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "ru.tsifrokayf.lyudskoe.manager"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.tsifrokayf.lyudskoe.manager"
        minSdk = 26
        targetSdk = 35
        versionCode = 15
        versionName = "2.8.0"
    }

    androidResources {
        noCompress += listOf("lyud")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signed externally in CI/release or via local signing config
            signingConfig = signingConfigs.getByName("debug")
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
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // On-device zstd binary-delta patcher, universal dexlib2 bytecode patcher & Google official APK v2/v3 signer
    implementation("com.github.luben:zstd-jni:1.5.6-8@aar")
    implementation("com.android.tools.build:apksig:8.11.1")
    implementation("com.android.tools.smali:smali-dexlib2:3.0.9")

    testImplementation("junit:junit:4.13.2")
}
