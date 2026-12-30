plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val orangeVersion = "0.5.0-alpha04"

configurations.all {
    exclude(group = "androidx.profileinstaller")
}

android {
    namespace = "com.alice.tusi"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.alice.tusi"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "1.0.4-sxppya"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        androidResources {
            localeFilters += listOf("zh", "zh-rCN", "en")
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

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            isShrinkResources = true
            signingConfig = null
            vcsInfo {
                include = false
            }
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "META-INF/version-control-info.textproto",
                "kotlin-tooling-metadata.json",
                "kotlin/**/*.kotlin_builtins",
                "DebugProbesKt.bin",
            )
        }
    }
}

dependencies {
    implementation(project(":iconkit"))

    implementation("io.github.brhiza:orange-core:$orangeVersion")
    implementation("io.github.brhiza:orange-glass:$orangeVersion")
    implementation("io.github.brhiza:orange-ui:$orangeVersion")
    implementation("io.github.brhiza:orange-preference:$orangeVersion")
    implementation("io.github.brhiza:orange-navigation:$orangeVersion")

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.bouncycastle:bcpkix-jdk15to18:1.87")
}
