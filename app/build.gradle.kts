plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.heytesla.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.heytesla.app"
        minSdk = 36
        targetSdk = 36
        versionCode = 121
        versionName = "1.3.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // sherpa-onnx AAR은 4개 ABI를 담는다. 대상 기기(arm64)만 포함해 APK 증가를 줄인다.
        ndk {
            abiFilters += "arm64-v8a"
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

    sourceSets["main"].resources.srcDir("src/main/proto/licenses")
    // gitignore된 로컬 모델. tools/prepare_sherpa_ko.py로 준비한다.
    sourceSets["main"].assets.srcDir("../.local-models/sherpa-assets")

    androidResources {
        noCompress += "onnx"
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("com.boltfortesla:tesla-fleet-sdk-kotlin-android:3.1.5") { isTransitive = false }
    implementation("com.google.protobuf:protobuf-javalite:3.25.5")
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("org.json:json:20250517")
    implementation(files("../.local-models/sherpa-onnx-1.13.8.aar"))
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

tasks.withType<Test>().configureEach {
    val realSilero = providers.systemProperty("heytesla.realSileroHostTest").orNull == "true"
    if (realSilero) systemProperty("heytesla.realSileroHostTest", "true")
    val externalE2e = realSilero || !providers.environmentVariable("HEY_TESLA_E2E_PYTHON").orNull.isNullOrBlank()
    inputs.property("externalVoiceE2e", externalE2e)
    outputs.doNotCacheIf("외부 Silero 런타임 사용") { externalE2e }
    outputs.upToDateWhen { !externalE2e }
}
