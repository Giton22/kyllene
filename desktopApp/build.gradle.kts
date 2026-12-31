import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractProguardTask
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

// The desktop app: an experiment that runs the shared screens in a window. Like the Android app, a local build
// is 0.1.0; -PappVersion sets it. A release also sets -PreleasesRepo=owner/name, where the app looks for updates.
val appVersion = (findProperty("appVersion") as String?)?.removePrefix("v") ?: "0.1.0"
val releasesRepo = (findProperty("releasesRepo") as String?).orEmpty()

kotlin {
    jvm()

    sourceSets {
        jvmMain.dependencies {
            implementation(projects.shared.ui)
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.koin.core)
            // A chat window's own view models.
            implementation(libs.lifecycle.viewmodel.compose)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.jbr.api)
            // Chromium for widgets and plugin pages; the runtime brings it (see libs.versions.toml).
            compileOnly(libs.jcef)
            // Windows' global hotkey for the quick entry.
            implementation(libs.jna.platform)
            // The tray's, quick entry's and system prompts' words (src/jvmMain/composeResources).
            implementation(compose.components.resources)
            // FileKit uses the same D-Bus runtime; the Linux shortcut portal uses no file descriptors.
            implementation(libs.dbus.core)
        }
        jvmTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlin.test)
            implementation(compose.desktop.uiTestJUnit4)
            implementation(compose.desktop.currentOs)
            // JCEF's plain classes (its cookie), which tests on any JDK can load.
            implementation(libs.jcef)
        }
    }
}

// The desktop app's own words: the tray, the quick entry, notifications and the storage prompt. values/ is English,
// one folder per language beside it, as in shared/ui (docs/i18n.md). They follow the system's language.
compose.resources {
    packageOfResClass = "dev.hermeskotlin.desktop.resources"
    // "auto" looks for the library in commonMain, which a desktop-only module doesn't use.
    generateResClass = always
}

compose.desktop {
    application {
        mainClass = "dev.hermeskotlin.desktop.MainKt"
        // Installers need a JetBrains Runtime SDK with JCEF (jpackage, and Chromium for widgets); Android Studio's
        // runtime, which Gradle often runs on, has neither. `run` uses it too.
        providers.environmentVariable("HERALD_PACKAGING_JDK").orNull?.let { javaHome = it }
        jvmArgs += "-Dherald.version=$appVersion"
        if (releasesRepo.isNotEmpty()) jvmArgs += "-Dherald.releasesRepo=$releasesRepo"
        // Herald sits in the tray for hours: G1 hands an idle heap back to the system each minute (JEP 346),
        // and the many equal strings of chat JSON share their bytes.
        jvmArgs += listOf("-XX:G1PeriodicGCInterval=60000", "-XX:+UseStringDeduplication")
        // JNA (DPAPI, the global hotkey), Skia and JCEF's Chromium load native code, which newer JDKs warn about and
        // will block.
        jvmArgs += "--enable-native-access=ALL-UNNAMED,jcef"
        // On X11 the Flatpak names its windows after its app ID, so shells match them to its desktop entry
        // (LinuxWindowClass.kt); AWT keeps that name in a private field.
        if (System.getProperty("os.name").startsWith("Linux")) jvmArgs += "--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED"

        // Desktop ProGuard is disabled: even with optimize=false and obfuscate=false, ProGuard's single-threaded
        // CodePreverifier took 2.5–3.5 minutes on every desktop/Flatpak build to save ~12–15 MB on a ~200 MB JCEF
        // installer. Keep proguard-rules.pro intact in case shrinking is re-enabled later.
        buildTypes.release.proguard {
            isEnabled = false
            obfuscate = false
            optimize = false
            configurationFiles.from(project.file("proguard-rules.pro"))
        }

        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "Kyllene"
            packageVersion = appVersion
            description = "Kyllene for Hermes Agent"
            vendor = "Kyllene"
            // The JDK modules the app reaches: the default set misses DPAPI's JNA, SQLite and the JDK's own HTTP bits.
            // jdk.accessibility carries the Java Access Bridge that Windows screen readers (NVDA, JAWS) talk to; jcef
            // the Chromium that shows widgets and plugin pages, with its own files.
            modules("java.management", "java.naming", "java.net.http", "java.sql", "jdk.unsupported", "jdk.accessibility", "jcef")
            // D-Bus EXTERNAL authentication reads UnixSystem from this module.
            if (System.getProperty("os.name").startsWith("Linux")) modules("jdk.security.auth")
            windows {
                menuGroup = "Kyllene"
                // Keeps upgrades in place: one Kyllene in Programs and Features, whatever the version.
                upgradeUuid = "5b0f3c8e-6f2a-4d0e-9a41-3c7d2e8b9f10"
                iconFile.set(project.file("icons/herald.ico"))
                // Herald keeps its data in the user's profile, so it installs there too, with no admin prompt.
                perUserInstall = true
                shortcut = true
            }
            macOS {
                bundleID = "dev.hermeskotlin.herald"
                // macOS takes no version below 1.0.0 for an app; the app itself still shows its real one.
                if (appVersion.startsWith("0.")) packageVersion = "1.0.0"
                // herald:// links open in Herald (Windows registers them at launch; see WindowsToasts).
                infoPlist {
                    extraKeysRawXml = """
                        <key>CFBundleURLTypes</key>
                        <array>
                            <dict>
                                <key>CFBundleURLName</key>
                                <string>Kyllene link</string>
                                <key>CFBundleURLSchemes</key>
                                <array><string>herald</string></array>
                            </dict>
                        </array>
                    """.trimIndent()
                }
                iconFile.set(project.file("icons/herald.icns"))
            }
            linux {
                iconFile.set(project.file("icons/herald.png"))
                shortcut = true
                appCategory = "Network"
            }
        }
    }
}

// The installer bundles the runtime it's made with. Herald's title bar is drawn through JetBrains Runtime's window
// decorations; any other JDK shows the OS's own bar over the app, so an installer made with one stops here.
afterEvaluate {
    val runtime = File(compose.desktop.application.javaHome, "release")
    val needsJbr: (Task) -> Unit = {
        it.doFirst {
            check(runtime.isFile && runtime.readText().contains("IMPLEMENTOR=\"JetBrains") && runtime.readText().contains(" jcef")) {
                "The installer needs JetBrains Runtime (a JBR SDK with JCEF, jbrsdk_jcef, which has jpackage), " +
                    "not ${runtime.parent}: set HERALD_PACKAGING_JDK to one."
            }
        }
    }
    // jlink comes first and would fail on the missing jcef module with a less helpful message.
    tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask>().configureEach(needsJbr)
    tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach(needsJbr)
}

// Compose trims the runtime with jlink's --strip-native-commands, which drops each module's bin/ files. For jcef those
// are Chromium's own: its helper process, ICU data, resource packs and locales, without which it crashes on start. They
// go back in from the packaging JDK, by the module's own list of them.
afterEvaluate {
    val jdk = File(compose.desktop.application.javaHome)
    tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask>().configureEach {
        val runtime = destinationDir
        // The PDF viewer parses each document in a child JVM started from the runtime's own launcher
        // (DesktopPdf.kt), which --strip-native-commands removes too. It's the same JDK build, so it goes back as is.
        doLast {
            val name = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
            val java = runtime.get().asFile.resolve("bin/$name")
            File(jdk, "bin/$name").copyTo(java, overwrite = true)
            check(java.setExecutable(true, false) && java.canExecute()) { "Couldn't make $java executable" }
        }
        doLast {
            val jmod = File(jdk, "jmods/jcef.jmod")
            if (!jmod.isFile) return@doLast
            val tool = File(jdk, if (System.getProperty("os.name").startsWith("Windows")) "bin/jmod.exe" else "bin/jmod")
            val list = ProcessBuilder(tool.path, "list", jmod.path).redirectErrorStream(true).start()
            val entries = list.inputStream.bufferedReader().readLines()
            check(list.waitFor() == 0) { "Couldn't list jcef.jmod:\n${entries.joinToString("\n")}" }
            val bin = runtime.get().asFile.resolve("bin")
            entries.filter { it.startsWith("bin/") }.map { it.removePrefix("bin/") }
                // The remote-process server is for JCEF's out-of-process mode, which Herald doesn't use.
                .filterNot { it.startsWith("cef_server") }
                .forEach { File(jdk, "bin/$it").copyTo(File(bin, it), overwrite = true) }
            // On Linux Chromium's helper process is a native-lib entry, lib/jcef_helper, and jlink writes those without
            // the executable bit: Chromium then can't start it, and no widget or plugin page renders in the .deb.
            val helper = runtime.get().asFile.resolve("lib/jcef_helper")
            if (helper.isFile) {
                check(helper.setExecutable(true, false) && helper.canExecute()) { "Couldn't make $helper executable" }
            }
        }
    }
}

// On macOS, JBR keeps Chromium Embedded Framework and the JCEF helper apps beside Home in Contents/Frameworks, outside
// jcef.jmod. jlink only produces Home and jpackage copies only that into Contents/runtime/Contents/Home, so the
// frameworks must be copied into the app image with symlinks intact and signed inside-out before jpackage wraps the
// app into a DMG.
if (System.getProperty("os.name").startsWith("Mac")) {
    afterEvaluate {
        val jdk = File(compose.desktop.application.javaHome)
        val macOs = compose.desktop.application.nativeDistributions.macOS
        val macSigning = macOs.signing
        val signEnabled = macSigning.sign
        val signIdentity = macSigning.identity
        val signKeychain = macSigning.keychain
        val signPrefix = macSigning.prefix
        val bundleId = macOs.bundleID
        val isAppStore = macOs.appStore
        val projectDirFile = projectDir
        val rootDirFile = rootDir

        tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
            if (targetFormat != TargetFormat.AppImage) return@configureEach
            val appDestDir = destinationDir
            val appPackageName = packageName
            val appEntitlements = macEntitlementsFile
            val runtimeEntitlements = macRuntimeEntitlementsFile

            doLast {
                fun runChecked(vararg command: String) {
                    val process = ProcessBuilder(*command).redirectErrorStream(true).start()
                    val output = process.inputStream.bufferedReader().readText()
                    check(process.waitFor() == 0) {
                        "Command failed (${command.joinToString(" ")}):\n$output"
                    }
                }

                // Returns 1 for a Mach-O executable (needs entitlements), 0 for a Mach-O library/bundle, or null.
                fun machOKind(file: File): Int? {
                    val length = file.length()
                    if (length < 16L) return null
                    return RandomAccessFile(file, "r").use { raf ->
                        fun readHeader(offset: Long): Int? {
                            if (offset < 0L || offset + 16L > length) return null
                            raf.seek(offset)
                            val littleEndian = when (raf.readInt()) {
                                0xCEFAEDFE.toInt(), 0xCFFAEDFE.toInt() -> true
                                0xFEEDFACE.toInt(), 0xFEEDFACF.toInt() -> false
                                else -> return null
                            }
                            raf.seek(offset + 12L)
                            val rawType = raf.readInt()
                            val fileType = if (littleEndian) Integer.reverseBytes(rawType) else rawType
                            return if (fileType == 2) 1 else 0 // MH_EXECUTE == 2
                        }
                        when (raf.readInt()) {
                            0xCAFEBABE.toInt() -> {
                                // Distinguish Mach-O universal binaries from Java .class files (major version >= 45).
                                val archCount = raf.readInt()
                                if (archCount !in 1..20 || length < 8L + archCount.toLong() * 20L) return@use null
                                raf.seek(16L)
                                readHeader(Integer.toUnsignedLong(raf.readInt()))
                            }
                            0xCAFEBABF.toInt() -> {
                                val archCount = raf.readInt()
                                if (archCount !in 1..20 || length < 8L + archCount.toLong() * 32L) return@use null
                                raf.seek(16L)
                                readHeader(raf.readLong())
                            }
                            else -> readHeader(0L)
                        }
                    }
                }

                fun readBundleExecutable(plistFile: File, fallback: String): String {
                    if (!plistFile.isFile) return fallback
                    val text = runCatching { plistFile.readText() }.getOrNull() ?: return fallback
                    val match = Regex("<key>CFBundleExecutable</key>\\s*<string>([^<]+)</string>").find(text)
                    return match?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
                }

                fun collectBundleMainExecutables(bundle: File): List<Path> {
                    val paths = mutableListOf<Path>()
                    if (bundle.name.endsWith(".framework")) {
                        val fallback = bundle.name.removeSuffix(".framework")
                        val rootExec = readBundleExecutable(bundle.resolve("Resources/Info.plist"), fallback)
                        paths.add(bundle.resolve(rootExec).toPath().normalize())
                        val versionsDir = bundle.resolve("Versions")
                        if (versionsDir.isDirectory && !Files.isSymbolicLink(versionsDir.toPath())) {
                            versionsDir.listFiles()?.forEach { version ->
                                if (version.isDirectory && !Files.isSymbolicLink(version.toPath())) {
                                    val verExec = readBundleExecutable(version.resolve("Resources/Info.plist"), fallback)
                                    paths.add(version.resolve(verExec).toPath().normalize())
                                }
                            }
                        }
                    } else {
                        val fallback = bundle.name.substringBeforeLast('.')
                        val execName = readBundleExecutable(bundle.resolve("Contents/Info.plist"), fallback)
                        paths.add(bundle.resolve("Contents/MacOS").resolve(execName).toPath().normalize())
                    }
                    return paths
                }

                val sourceFrameworks = jdk.canonicalFile.parentFile?.resolve("Frameworks")
                check(sourceFrameworks != null && sourceFrameworks.isDirectory) {
                    "Expected macOS JBR Frameworks directory beside $jdk at $sourceFrameworks"
                }

                val appDir = appDestDir.get().asFile.resolve("${appPackageName.get()}.app")
                val runtimeDir = appDir.resolve("Contents/runtime")
                check(runtimeDir.isDirectory) { "Expected bundled runtime at $runtimeDir" }
                val destFrameworks = runtimeDir.resolve("Contents/Frameworks")

                if (Files.exists(destFrameworks.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    runChecked("/bin/rm", "-rf", destFrameworks.path)
                }
                // Preserve .framework symlinks (such as Versions/Current) and helper bundle structure.
                runChecked("/bin/cp", "-RpP", sourceFrameworks.path, destFrameworks.path)
                // Strip Finder/quarantine extended attributes that make codesign reject bundles.
                ProcessBuilder("/usr/bin/xattr", "-cr", destFrameworks.path)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                    .waitFor()

                val cefFramework = listOf(
                    destFrameworks.resolve("cef_server.app/Contents/Frameworks/Chromium Embedded Framework.framework"),
                    destFrameworks.resolve("Chromium Embedded Framework.framework"),
                ).firstOrNull { it.isDirectory && it.resolve("Chromium Embedded Framework").isFile }
                check(cefFramework != null) {
                    "Missing macOS Chromium Embedded Framework bundle under $destFrameworks"
                }

                val useCert = signEnabled.getOrElse(false)
                val resolvedIdentity = if (useCert) {
                    val raw = signIdentity.orNull?.takeIf { it.isNotBlank() }
                        ?: error("compose.desktop.mac.sign is true but signing identity is not set")
                    when {
                        raw.startsWith("Developer ID Application:") ||
                            raw.startsWith("3rd Party Mac Developer Application:") -> raw
                        isAppStore -> "3rd Party Mac Developer Application: $raw"
                        else -> "Developer ID Application: $raw"
                    }
                } else {
                    "-"
                }
                val resolvedKeychain = if (useCert) {
                    signKeychain.orNull?.takeIf { it.isNotBlank() }?.let { path ->
                        listOf(File(path), projectDirFile.resolve(path), rootDirFile.resolve(path))
                            .firstOrNull { it.exists() }
                            ?: error("Signing keychain not found: $path")
                    }
                } else {
                    null
                }
                val resolvedPrefix = if (useCert) {
                    signPrefix.orNull?.takeIf { it.isNotBlank() }
                        ?: bundleId?.takeIf { '.' in it }?.substringBeforeLast('.')?.plus(".")
                } else {
                    null
                }
                val runtimeEntFile = runtimeEntitlements.orNull?.asFile
                val appEntFile = appEntitlements.orNull?.asFile

                fun codesign(target: File, entitlements: File?) {
                    val command = mutableListOf("/usr/bin/codesign", "--force", "--options", "runtime")
                    if (useCert) {
                        command += "--timestamp"
                        if (resolvedPrefix != null) command += listOf("--prefix", resolvedPrefix)
                    }
                    command += listOf("--sign", resolvedIdentity)
                    if (resolvedKeychain != null) command += listOf("--keychain", resolvedKeychain.absolutePath)
                    if (entitlements != null) command += listOf("--entitlements", entitlements.absolutePath)
                    command += target.absolutePath
                    runChecked(*command.toTypedArray())
                }

                // Mark the app image as signed before sealing Kyllene.app so JDK 25 jpackage --type dmg copies it
                // verbatim instead of running AppImageSigner, which strips Hardened Runtime/entitlements and breaks
                // nested framework/helper bundle signatures.
                val jpackageXml = appDir.resolve("Contents/app/.jpackage.xml")
                if (jpackageXml.isFile) {
                    if (!jpackageXml.canWrite()) jpackageXml.setWritable(true, true)
                    val xml = jpackageXml.readText()
                    val updated = when {
                        xml.contains("<signed>false</signed>") ->
                            xml.replace("<signed>false</signed>", "<signed>true</signed>")
                        xml.contains("<signed>true</signed>") -> xml
                        xml.contains("</jpackage-state>") ->
                            xml.replace("</jpackage-state>", "  <signed>true</signed>\n</jpackage-state>")
                        else -> xml
                    }
                    if (updated != xml) jpackageXml.writeText(updated)
                }

                // On x86_64 unsigned builds, Compose's NoCertificateSigner strips signatures from Contents/Home
                // without ad-hoc re-signing them; include Contents/Home so every runtime binary is consistently signed.
                val rootsToSign = if (!useCert && System.getProperty("os.arch") != "aarch64") {
                    listOf(destFrameworks, runtimeDir.resolve("Contents/Home"))
                } else {
                    listOf(destFrameworks)
                }

                val machOFiles = mutableListOf<Pair<File, Int>>()
                val nestedBundles = mutableListOf<File>()
                rootsToSign.filter { it.isDirectory }.forEach { rootDirToSign ->
                    val rootPath = rootDirToSign.toPath()
                    Files.walkFileTree(
                        rootPath,
                        object : SimpleFileVisitor<Path>() {
                            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                                if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                                val file = dir.toFile()
                                if (!file.canWrite()) file.setWritable(true, true)
                                val name = file.name
                                if (dir != rootPath &&
                                    (name.endsWith(".framework") || name.endsWith(".app") || name.endsWith(".xpc"))
                                ) {
                                    nestedBundles += file
                                }
                                return FileVisitResult.CONTINUE
                            }

                            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                                if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                                val file = path.toFile()
                                if (!file.canWrite()) file.setWritable(true, true)
                                machOKind(file)?.let { kind -> machOFiles += file to kind }
                                return FileVisitResult.CONTINUE
                            }
                        },
                    )
                }

                // Exclude each nested bundle's own CFBundleExecutable from the bare-file pass so signing a bundle's
                // main executable never signs an outer bundle before its inner frameworks and helpers are signed.
                val bundleMainExecutables = nestedBundles.flatMapTo(mutableSetOf()) { collectBundleMainExecutables(it) }
                val signingTargets = buildList {
                    machOFiles
                        .filterNot { (file, _) -> file.toPath().normalize() in bundleMainExecutables }
                        .forEach { (file, kind) ->
                            add(Triple(file, false, if (kind == 1) runtimeEntFile else null))
                        }
                    nestedBundles.forEach { bundle ->
                        add(Triple(bundle, true, if (bundle.name.endsWith(".framework")) null else runtimeEntFile))
                    }
                }

                // Sign strictly inside-out (deepest paths first, bare binaries before bundles at the same depth),
                // then runtime and app.
                signingTargets
                    .sortedWith(
                        compareByDescending<Triple<File, Boolean, File?>> { it.first.toPath().nameCount }
                            .thenBy { it.second }
                            .thenBy { it.first.path },
                    )
                    .forEach { (target, _, entitlements) -> codesign(target, entitlements) }
                codesign(runtimeDir, runtimeEntFile)
                codesign(appDir, appEntFile)
                runChecked("/usr/bin/codesign", "--verify", "--deep", "--strict", "--verbose=2", appDir.absolutePath)
            }
        }
    }
}

// An installed Herald on Windows reads its classes from a shared archive beside the app (AppCDS), so a launch skips
// reading and checking them again: about 2.1s to the window becomes 1.2s. Herald makes the archive itself, in the
// background, after the first launch and after each update (see ClassArchive). Only Windows: Herald installs into the
// user's own profile there, where it can write; on macOS and Linux the app's folder is read-only. Only the installer:
// `run` has no $APPDIR. Until the archive exists, the JVM goes on without it.
if (System.getProperty("os.name").startsWith("Windows")) {
    afterEvaluate {
        tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
            launcherJvmArgs.add("-XX:SharedArchiveFile=\$APPDIR/herald.jsa")
        }
        // Herald's archive sits on top of the JDK's own (classes.jsa), which jlink leaves out of the trimmed runtime
        // unless asked, and Compose doesn't ask. The runtime's java.exe (put back above for the PDF viewer) makes it:
        // it starts the runtime's own JVM, which archives the runtime's own modules.
        // On the runtime image itself, which both the app folder and the installers copy.
        val launcher = File(compose.desktop.application.javaHome, "bin/java.exe")
        tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask>().configureEach {
            val runtime = destinationDir
            doLast {
                val bin = runtime.get().asFile.resolve("bin")
                val java = File(bin, "java.exe")
                if (!java.isFile) launcher.copyTo(java)
                val dump = ProcessBuilder(java.path, "-Xshare:dump").redirectErrorStream(true).start()
                val output = dump.inputStream.bufferedReader().readText()
                check(dump.waitFor() == 0 && File(bin, "server/classes.jsa").isFile) { "No CDS archive for the runtime:\n$output" }
            }
        }
    }
}

// ProGuard reads junixsocket's Java 7 fallback classes, whose enclosing-method metadata is incompatible with
// shrinking. Keep its matching multi-release Java/native libraries intact, but analyze them when shrinking the app.
if (System.getProperty("os.name").startsWith("Linux")) {
    val junixsocketVersion = libs.versions.junixsocket.get()
    afterEvaluate {
        val shrinker = tasks.findByName("proguardReleaseJars") as? AbstractProguardTask ?: return@afterEvaluate
        // Snapshot the sources: inputFiles.from is a live set, so retaining it would make this collection recursive.
        val original = files(shrinker.inputFiles.from.toList())
        val nativeJars = original.filter {
            it.name.startsWith("junixsocket-common-") || it.name.startsWith("junixsocket-native-common-")
        }
        val expected = setOf("junixsocket-common-$junixsocketVersion.jar", "junixsocket-native-common-$junixsocketVersion.jar")
        val rules = layout.buildDirectory.file("secret-transport/native-libraries.pro")
        val prepare = tasks.register("prepareSecretTransportLibraries") {
            inputs.files(nativeJars)
            inputs.property("expectedJars", expected)
            outputs.file(rules)
            doLast {
                val jars = nativeJars.files
                check(jars.size == 2 && jars.map { it.name }.toSet() == expected) {
                    "Expected matching junixsocket libraries $expected, found ${jars.map { it.name }}"
                }
                val file = rules.get().asFile
                file.parentFile.mkdirs()
                file.writeText(jars.sortedBy { it.name }.joinToString("\n", postfix = "\n") {
                    "-libraryjars \"${it.invariantSeparatorsPath}\""
                })
            }
        }
        shrinker.inputFiles.setFrom(original - nativeJars)
        shrinker.inputs.files(nativeJars)
        shrinker.configurationFiles.from(prepare)
        val output = shrinker.destinationDir
        shrinker.doLast {
            nativeJars.forEach { it.copyTo(output.get().asFile.resolve(it.name), overwrite = true) }
        }
    }
}

// A failed check's message (which language, how wide) shows in the CI log, not only in the HTML report.
tasks.withType<Test>().configureEach {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
