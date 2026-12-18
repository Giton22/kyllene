import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// A release sets these from its tag (-PappVersion=0.2.0) and repo (-PreleasesRepo=owner/name); see
// .github/workflows/release.yml. Without -PappVersion, version.properties provides the default version
// (also read by F-Droid's AutoUpdate). A local or F-Droid build has no releasesRepo and never looks for updates.
// F-Droid ABI split builds pass -PabiFilter=<abi> (armeabi-v7a, arm64-v8a, x86, x86_64) to emit a single-ABI
// APK with versionCode = base * 10 + offset.
fun computeBaseVersionCode(version: String): Int {
    val (major, minor, patch) = version.substringBefore('-').split('.').map { it.toInt() }.plus(listOf(0, 0)).take(3)
    require(minor < 100 && patch < 100) { "appVersion $version: minor and patch must stay under 100" }
    return major * 10_000 + minor * 100 + patch
}

val versionProps = rootProject.file("version.properties").takeIf { it.exists() }?.let { file ->
    Properties().apply { file.inputStream().use(::load) }
}
val defaultAppVersion = versionProps?.getProperty("versionName")?.trim()?.takeIf { it.isNotEmpty() } ?: "0.1.0"
versionProps?.getProperty("versionCode")?.trim()?.toIntOrNull()?.let { declaredCode ->
    val expectedCode = computeBaseVersionCode(defaultAppVersion)
    require(declaredCode == expectedCode) {
        "version.properties has versionCode=$declaredCode but versionName=$defaultAppVersion expects $expectedCode"
    }
}
val appVersion = (findProperty("appVersion") as String?)?.removePrefix("v") ?: defaultAppVersion
val releasesRepo = (findProperty("releasesRepo") as String?).orEmpty()
val abiFilter = (findProperty("abiFilter") as String?)?.takeIf { it.isNotBlank() }
val abiVersionOffset = mapOf(
    "armeabi-v7a" to 1,
    "arm64-v8a" to 2,
    "x86" to 3,
    "x86_64" to 4,
)
if (abiFilter != null) {
    require(abiFilter in abiVersionOffset) {
        "Unknown abiFilter '$abiFilter' (expected one of ${abiVersionOffset.keys.joinToString()})"
    }
}

android {
    namespace = "dev.hermeskotlin.android"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        // The installed identity; the Kotlin packages keep their original dev.hermeskotlin name.
        applicationId = "dev.herald.android"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        // 1.2.3 -> 10203: each release installs over the last, as long as the tags only go up.
        val baseVersionCode = computeBaseVersionCode(appVersion)
        versionCode = abiFilter?.let { baseVersionCode * 10 + abiVersionOffset.getValue(it) } ?: baseVersionCode
        versionName = appVersion
        buildConfigField("String", "RELEASES_REPO", "\"$releasesRepo\"")
    }

    // Two distribution flavors: `full` includes the Wear OS Data Layer (Google Play Services Wearable), while
    // `foss` omits Google Play Services entirely for F-Droid (Pebble watch support stays enabled in both).
    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            isDefault = true
        }
        create("foss") {
            dimension = "distribution"
        }
    }

    // Omit Google Play's encrypted dependency metadata block from APKs and bundles (required by F-Droid).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Release signing comes from an untracked keystore.properties at the repo root
    // (storeFile, storePassword, keyAlias, keyPassword); without it release builds stay unsigned for F-Droid.
    val keystore = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { file ->
        Properties().apply { file.inputStream().use(::load) }
    }
    // A published APK signed with a debug key wouldn't install over the real one, so a release fails instead.
    // It fails when an APK is packaged, not when this project is configured: the desktop release sets releasesRepo
    // too, has no Android key, and configures every project.
    if (keystore == null && releasesRepo.isNotEmpty()) {
        val missing = "releasesRepo is set but keystore.properties is missing"
        tasks.configureEach { if (name.startsWith("package")) doFirst { throw GradleException(missing) } }
    }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore.getProperty("storeFile"))
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }

    // WebRTC's native library is 7–16 MB per ABI; compressed in the APK it is about a third of that.
    packaging { jniLibs.useLegacyPackaging = true }

    // A published GitHub release gets one APK per ABI beside the universal one; an F-Droid ABI split build
    // (-PabiFilter=...) emits only that ABI; other builds stay a single universal APK.
    splits {
        abi {
            isEnable = releasesRepo.isNotEmpty() || abiFilter != null
            reset()
            if (abiFilter != null) {
                include(abiFilter)
                isUniversalApk = false
            } else {
                include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
                isUniversalApk = true
            }
        }
    }

    testOptions.unitTests.isIncludeAndroidResources = true

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // CI runs lintDebug. Warnings count as errors, and the baseline holds the issues that were there when
    // lint was added, so any new issue fails the build; regenerate it with :androidApp:updateLintBaseline
    // after fixing some. Lint sees this module only: the shared KMP modules' one lint task reads just their
    // test sources, and they turn it off.
    lint {
        baseline = file("lint-baseline.xml")
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = false
        // Test code isn't shipped, and analysing it was most of lint's time in CI.
        ignoreTestSources = true
        disable += setOf(
            // Only fires on the untracked local.properties that Android Studio writes on Windows.
            "PropertyEscape",
            // These change when a library or Android version comes out, not when the code changes.
            "GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi",
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // "Kyllene Dev": a build that installs beside the real app, with its own data and sign-in, for trying work
        // in progress on a phone without touching the installed app. It's built like a release (R8, not
        // debuggable), so it scrolls and animates as the real app will; a debuggable Compose build runs far slower.
        // It keeps the debug key, so each one installs over the last.
        create("dev") {
            initWith(getByName("release"))
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }
}

val fullDevImplementation by configurations.creating

dependencies {
    implementation(projects.shared.ui)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.telecom)
    // Links in replies open in a Custom Tab; App lock asks through BiometricPrompt (needs a FragmentActivity).
    implementation(libs.androidx.browser)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)
    implementation(libs.koin.android)
    implementation(libs.androidx.health.connect)
    // The Wear OS companion's link to Kyllene's Wear OS app (wearApp), kept out of the `foss` flavor for F-Droid.
    "fullImplementation"(libs.play.services.wearable)
    "fullImplementation"(libs.kotlinx.coroutines.play.services)
    // The Pebble companion's link to Kyllene's Pebble watchapp (pebbleApp), through the Pebble phone app.
    implementation(libs.pebblekit2.client)
    debugImplementation(libs.compose.ui.tooling)
    fullDevImplementation(libs.androidx.car.app)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.ktor.client.mock)
}

apply(from = rootProject.file("gradle/robolectric.gradle.kts"))

tasks.withType<Test>().configureEach {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
}
