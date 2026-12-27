import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val localProperties = Properties().apply {
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.isFile) {
        localPropertiesFile.inputStream().use(::load)
    }
}

fun signingValue(envName: String, propertyName: String): String? =
    providers.environmentVariable(envName).orNull
        ?: localProperties.getProperty(propertyName)?.takeIf { it.isNotBlank() }

fun gitOutput(vararg args: String): String? = runCatching {
    val output = providers.exec {
        workingDir = rootProject.projectDir
        commandLine("git", *args)
    }.standardOutput.asText.get().trim()
    output.takeIf { it.isNotBlank() }
}.getOrNull()
val releaseVersionPattern = Regex("""\d+(?:\.\d+){2,3}""")
val githubRefType = providers.environmentVariable("GITHUB_REF_TYPE").orNull
val githubRefName = providers.environmentVariable("GITHUB_REF_NAME").orNull
val ciReleaseVersionName = if (githubRefType == "tag") {
    requireNotNull(githubRefName?.takeIf(releaseVersionPattern::matches)) {
        "Release tag must be a 3- or 4-component numeric version: ${githubRefName.orEmpty()}"
    }
} else {
    null
}
// K6.17-C1：versionName 不得依赖本地未提交状态（--dirty 会让同一提交产生不同版本号）。
// 正式发布用 CI tag；本地构建直接对齐当前 HEAD 短 SHA，保证每次提交都产出新版本号，
// 并可用 FUO_VERSION_NAME 显式覆盖。
val explicitVersionName = providers.environmentVariable("FUO_VERSION_NAME").orNull?.takeIf { it.isNotBlank() }
val gitVersionName = explicitVersionName
    ?: ciReleaseVersionName
    ?: gitOutput("rev-parse", "--short=7", "HEAD")
    ?: "0.1.0"
// versionCode tracks master commit count at the branch point so feature-branch
// commits do not bump it (avoids install conflicts across branches).
val gitVersionCodeBase = sequenceOf("master", "origin/master")
    .mapNotNull { ref -> gitOutput("merge-base", "HEAD", ref) }
    .firstOrNull()
    ?: "HEAD"
val explicitVersionCode = providers.environmentVariable("FUO_VERSION_CODE").orNull?.toIntOrNull()
val gitVersionCode = explicitVersionCode
    ?: (gitOutput("rev-list", "--count", gitVersionCodeBase)
        ?.toIntOrNull()
        ?.takeIf { it > 0 }
        ?: 1)
val fuoSigningStoreFile = signingValue("FUO_SIGNING_STORE_FILE", "fuo.signing.storeFile")
val fuoSigningStorePassword = signingValue("FUO_SIGNING_STORE_PASSWORD", "fuo.signing.storePassword")
val fuoSigningKeyAlias = signingValue("FUO_SIGNING_KEY_ALIAS", "fuo.signing.keyAlias")
val fuoSigningKeyPassword = signingValue("FUO_SIGNING_KEY_PASSWORD", "fuo.signing.keyPassword")
val hasFuoSigningConfig = listOf(
    fuoSigningStoreFile,
    fuoSigningStorePassword,
    fuoSigningKeyAlias,
    fuoSigningKeyPassword,
).all { !it.isNullOrBlank() }
android {
    namespace = "org.feeluown.mobile"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()

    defaultConfig {
        applicationId = "org.feeluown.mobile"
        minSdk = libs.versions.androidMinSdk.get().toInt()
        targetSdk = 35
        versionCode = gitVersionCode
        versionName = gitVersionName
        // K6.22-G：Android 真实平台适配 Instrumentation 测试入口。
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    sourceSets {
        getByName("main").assets.directories +=
            rootProject.file("shared/src/commonMain/resources").path
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        disable.add("NullSafeMutableLiveData")
    }

    signingConfigs {
        create("fuo") {
            if (hasFuoSigningConfig) {
                storeFile = rootProject.file(fuoSigningStoreFile!!)
                storePassword = fuoSigningStorePassword
                keyAlias = fuoSigningKeyAlias
                keyPassword = fuoSigningKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = if (hasFuoSigningConfig) {
                signingConfigs.getByName("fuo")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (hasFuoSigningConfig) {
                signingConfig = signingConfigs.getByName("fuo")
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":core:model"))
    implementation(project(":playback:api"))
    implementation(project(":playback:runtime"))
    implementation(project(":persistence:listening"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.compose.material3.expressive)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.jellyfin.media3.ffmpeg.decoder)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.lyricon.provider)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.xerial:sqlite-jdbc:3.51.3.0")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
