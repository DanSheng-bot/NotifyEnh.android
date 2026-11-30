import com.android.build.api.variant.HasUnitTestBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

fun getGitCommitCount(): Int {
    val process = ProcessBuilder("git", "rev-list", "--count", "HEAD").start()
    return try {
        process.inputStream.bufferedReader().readLine()?.trim()?.toInt() ?: 1
    } catch (_: Exception) {
        1
    }
}

fun getVersionName(): String {
    return SimpleDateFormat("yy.MM.dd", Locale.getDefault()).format(Date())
}

android {
    namespace = "com.dansheng.notifyenh"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.dansheng.notifyenh"
        minSdk = 30
        targetSdk = 37
        versionCode = getGitCommitCount()
        versionName = getVersionName()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    buildTypes {
        release {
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
    buildFeatures {
        compose = true
    }
}

@Suppress("UnstableApiUsage")
androidComponents {
    beforeVariants { variantBuilder ->
        (variantBuilder as HasUnitTestBuilder).enableUnitTest = true
    }
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val name = "NotifyEnh_v${android.defaultConfig.versionName}.apk"
            output.outputFileName.set(name)
        }
    }
}

dependencies {
    val bom = platform(libs.androidx.compose.bom)
    listOf("implementation", "androidTestImplementation", "debugImplementation").forEach {
        add(it, bom)
    }
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons.core)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)
    implementation(libs.compose.markdown)
    implementation(libs.kotlinx.collections.immutable)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.reorderable)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}