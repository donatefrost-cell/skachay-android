plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
    id("com.android.compose.screenshot") version "0.0.1-alpha16"
}

ktlint {
    version.set("1.8.0")
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencyLocking {
    lockAllConfigurations()
}

// Patch build-tool transitive dependencies because CI scans the complete lockfile, including lint/ktlint classpaths.
configurations.configureEach {
    resolutionStrategy.force(
        "ch.qos.logback:logback-classic:1.6.6",
        "ch.qos.logback:logback-core:1.6.6",
        "com.google.guava:guava:33.7.2-jre",
        "org.apache.commons:commons-lang3:3.22.0",
        "org.apache.httpcomponents:httpclient:4.5.14",
        "org.bouncycastle:bcpkix-jdk18on:1.86",
        "org.bouncycastle:bcprov-jdk18on:1.86",
        "org.bouncycastle:bcutil-jdk18on:1.86",
    )
}

val releaseVersion =
    providers
        .gradleProperty("releaseVersion")
        .orElse("0.1.0")
        .get()
        .removePrefix("v")
require(Regex("\\d{1,4}\\.\\d{1,3}(?:\\.\\d{1,3})?").matches(releaseVersion)) {
    "releaseVersion должен иметь вид 1.0 или 1.0.1"
}
val releaseParts = releaseVersion.split('.').map(String::toInt)
val releaseCode = releaseParts[0] * 1_000_000 + releaseParts[1] * 1_000 + releaseParts.getOrElse(2) { 0 }
require(releaseParts[0] <= 2099 && releaseCode in 1..2_100_000_000) { "Недопустимый номер версии" }

val testX86 = providers.gradleProperty("testX86").orNull == "true"

// Release CI passes -PabiSplits=true: one APK per ARM ABI plus the universal APK that older versions update from.
val abiSplits = providers.gradleProperty("abiSplits").orNull == "true"
val targetAbis = if (testX86) listOf("x86_64") else listOf("arm64-v8a", "armeabi-v7a")

val signingNames =
    listOf(
        "SKACHAY_KEYSTORE_PATH",
        "SKACHAY_KEYSTORE_PASSWORD",
        "SKACHAY_KEY_ALIAS",
        "SKACHAY_KEY_PASSWORD",
    )
val signingValues = signingNames.map { providers.environmentVariable(it).orNull }
require(signingValues.all { it.isNullOrBlank() } || signingValues.none { it.isNullOrBlank() }) {
    "Для подписывания нужны путь к ключу, оба пароля и псевдоним ключа"
}

android {
    namespace = "ru.skachay.app"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    experimentalProperties["android.experimental.enableScreenshotTest"] = true

    defaultConfig {
        applicationId = "ru.skachay.app"
        minSdk = 26
        targetSdk = 37
        versionCode = releaseCode
        versionName = releaseVersion
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["disableAnalytics"] = "true"

        if (!abiSplits) {
            ndk {
                abiFilters += targetAbis
            }
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    splits {
        abi {
            isEnable = abiSplits
            reset()
            include(*targetAbis.toTypedArray())
            isUniversalApk = true
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (signingValues.none { it.isNullOrBlank() }) {
            create("production") {
                storeFile = file(requireNotNull(signingValues[0]))
                storePassword = requireNotNull(signingValues[1])
                keyAlias = requireNotNull(signingValues[2])
                keyPassword = requireNotNull(signingValues[3])
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("production")
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        // The release APK intentionally targets ARM phones; x86 variants would substantially increase its download size.
        disable += "ChromeOsAbiSupport"
        // Dependency versions are pinned and scanned by CI. New releases should not break an unchanged build.
        disable += "GradleDependency"
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets["main"].assets.srcDir(rootProject.layout.projectDirectory.dir("recipe-defaults"))

    packaging {
        jniLibs.useLegacyPackaging = true
        if (abiSplits) {
            // Without ndk.abiFilters the universal APK would also carry the engine's x86 libraries (about 100 MB).
            jniLibs.excludes += listOf("x86", "x86_64", "arm64-v8a", "armeabi-v7a").filter { it !in targetAbis }.map { "lib/$it/**" }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.lifecycle:lifecycle-runtime:2.11.0")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("io.coil-kt.coil3:coil-compose:3.6.3")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.6.3")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("com.google.re2j:re2j:1.8")
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.23.0"))
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("commons-io:commons-io:2.22.0")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
    screenshotTestImplementation("androidx.compose.ui:ui-tooling:1.12.1")
    screenshotTestImplementation("com.android.tools.screenshot:screenshot-validation-api:0.0.1-alpha17")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.09.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
