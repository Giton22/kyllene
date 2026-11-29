plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

kotlin {
    android {
        namespace = "dev.hermeskotlin.core"
        compileSdk {
            version = release(libs.versions.android.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
            }
        }
        minSdk = libs.versions.android.minSdk.get().toInt()
        withHostTest {}
    }

    iosArm64()
    iosSimulatorArm64()

    // The desktop app (experimental).
    jvm()

    // Asked for by name: a hand-made source set (jvmShared) otherwise turns it off, and iosMain with it.
    applyDefaultHierarchyTemplate()

    sourceSets {
        // What Android and the desktop share: the JDK's crypto, text and time, jsoup and OkHttp.
        val jvmShared by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.ktor.client.okhttp)
                implementation(libs.jsoup)
                implementation(libs.markdown.parser)
            }
        }
        androidMain.get().dependsOn(jvmShared)
        jvmMain.get().dependsOn(jvmShared)
        val jvmSharedTest by creating { dependsOn(commonTest.get()) }
        getByName("androidHostTest").dependsOn(jvmSharedTest)
        jvmTest.get().dependsOn(jvmSharedTest)
        jvmMain.dependencies {
            implementation(libs.sqlite.bundled)
            implementation(libs.jna.platform)
            implementation(libs.desktop.webrtc)
            implementation(libs.dbus.core)
            if (System.getProperty("os.name").startsWith("Linux")) {
                val classifier = when (System.getProperty("os.arch")) {
                    "amd64", "x86_64" -> "linux-x86_64"
                    "aarch64" -> "linux-aarch64"
                    else -> null
                }
                classifier?.let { runtimeOnly("${libs.desktop.webrtc.get()}:$it") }
                implementation(libs.dbus.unix)
                implementation(libs.junixsocket.common)
                runtimeOnly(libs.junixsocket.native)
            } else if (System.getProperty("os.name").orEmpty().startsWith("Windows")) {
                // Windows' Core Audio backend; no D-Bus or junixsocket there.
                val classifier = when (System.getProperty("os.arch")) {
                    "amd64", "x86_64" -> "windows-x86_64"
                    "aarch64" -> "windows-aarch64"
                    else -> null
                }
                classifier?.let { runtimeOnly("${libs.desktop.webrtc.get()}:$it") }
            }
        }
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
            api(projects.shared.wearlink)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.koin.core)
            implementation(libs.room.runtime)
        }
        androidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
            implementation(libs.jsoup)
            implementation(libs.markdown.parser)
            implementation(libs.koin.android)
            implementation(libs.androidx.core.ktx)
            implementation(libs.webrtc.android)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
            implementation(libs.sqlite.bundled)
            implementation(libs.cryptography.core)
            implementation(libs.cryptography.provider.optimal)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
    }
}

dependencies {
    add("kspAndroid", libs.room.compiler)
    add("kspIosArm64", libs.room.compiler)
    add("kspIosSimulatorArm64", libs.room.compiler)
    add("kspJvm", libs.room.compiler)
}

room {
    schemaDirectory("$projectDir/schemas")
}

// Lint only ever gets this module's test sources, and the app's lint ignores those (see androidApp).
tasks.matching { it.name == "lintAnalyzeAndroidHostTest" }.configureEach { enabled = false }

tasks.withType<Test>().configureEach {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
}
