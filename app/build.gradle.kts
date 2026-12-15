import java.nio.file.Files
import java.util.Base64

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

val signReleaseInCi = providers.environmentVariable("CI_SIGN_ANDROID_RELEASE").orNull == "true"

fun signingSecret(name: String): String = providers.environmentVariable(name).orNull
    ?.takeIf { it.isNotBlank() }
    ?: error("Missing Android release signing secret: $name")

android {
    namespace = "com.lebaillyapp.beatvibrator"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lebaillyapp.beatvibrator"
        minSdk = 28
        targetSdk = 35
        versionCode = 4
        versionName = "1.1.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val ciReleaseSigning = if (signReleaseInCi) {
        signingConfigs.create("ciRelease") {
            storeType = "JKS"
            storePassword = signingSecret("ANDROID_KEYSTORE_PASSWORD")
            keyAlias = signingSecret("ANDROID_KEY_ALIAS")
            keyPassword = signingSecret("ANDROID_KEY_PASSWORD")

            val keystoreBytes = Base64.getDecoder().decode(signingSecret("ANDROID_KEYSTORE_BASE64").trim())
            storeFile = Files.createTempFile("beatvibrator-release-", ".jks").toFile().apply {
                deleteOnExit()
                writeBytes(keystoreBytes)
            }
        }
    } else null

    buildTypes {
        release {
            signingConfig = ciReleaseSigning
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)

    implementation ("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation ("androidx.compose.foundation:foundation:1.8.2")
    implementation ("androidx.compose.ui:ui:1.8.2")
    //Material icons
    implementation("androidx.compose.material:material-icons-extended")

    //Di - Hilt ---
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")
    //ExoPlayer ---
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    //Test Stuff ---
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
