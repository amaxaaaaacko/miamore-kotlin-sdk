plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("maven-publish")
}

android {
    namespace = "com.miamore.sdk"
    compileSdk = 35

    defaultConfig {
        minSdk = 21
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // No targetSdk on a library defaultConfig in modern AGP; targetSdk is an app concern.
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        // java.time is used throughout the SDK (ISO-8601 instants). Desugaring backports it to API 21+.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        targetSdk = 35
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.2")

    // Google Play Billing (subscriptions). Pin explicitly; bump deliberately and re-test purchase flows.
    api("com.android.billingclient:billing-ktx:9.1.0")

    // Networking (mirrors URLSession usage in the Swift SDK).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // JSON (mirrors Codable usage in the Swift SDK).
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Process-wide foreground/background lifecycle for app-open auto-tracking.
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")

    // Tells the funnel page from any other page or frame that calls the app (see MiaMoreFunnelView).
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.core:core:1.15.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // ProductDetails parses JSON; android.jar has only stubs of it.
    testImplementation("org.json:json:20240303")

    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.github.amaxaaaaacko"
            artifactId = "miamore-kotlin-sdk"
            version = System.getenv("RELEASE_VERSION") ?: "0.1.5"
        }
    }
}

// The "release" software component (registered by android.publishing.singleVariant above) only
// exists once the Android Gradle Plugin has finished configuring variants, so it must be attached
// from afterEvaluate rather than inline inside the `publications` block above.
afterEvaluate {
    publishing.publications.getByName<MavenPublication>("release") {
        from(components["release"])
    }
}
