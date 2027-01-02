package dev.hermeskotlin.desktop.web

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Guards against initializing JCEF on macOS when the bundled Chromium Embedded Framework is absent. */
class JcefAvailabilityTest {

    @Test
    fun macOsIsUnavailableWhenFrameworkBundleIsMissing() {
        withTempDir { root ->
            val missing = root.resolve("Contents/$MACOS_CEF_FRAMEWORK_RELATIVE_PATH")
            assertFalse(
                isJcefAvailable(
                    hasJcefModule = true,
                    osName = "Mac OS X",
                    macFrameworkPath = { missing.path },
                ),
            )
        }
    }

    @Test
    fun macOsIsUnavailableWhenFrameworkPathIsNotADirectoryOrBinaryIsADirectory() {
        withTempDir { root ->
            val fileAsFramework = root.resolve("Contents/$MACOS_CEF_FRAMEWORK_RELATIVE_PATH").apply {
                parentFile.mkdirs()
                writeText("not-a-bundle")
            }
            assertFalse(
                isJcefAvailable(
                    hasJcefModule = true,
                    osName = "Mac OS X",
                    macFrameworkPath = { fileAsFramework.path },
                ),
            )
        }

        withTempDir { root ->
            val frameworkDir = root.resolve("Contents/$MACOS_CEF_FRAMEWORK_RELATIVE_PATH").apply { assertTrue(mkdirs()) }
            assertTrue(frameworkDir.resolve(MACOS_CEF_FRAMEWORK_BINARY).mkdirs())
            assertFalse(
                isJcefAvailable(
                    hasJcefModule = true,
                    osName = "Mac OS X",
                    macFrameworkPath = { frameworkDir.path },
                ),
            )
        }
    }

    @Test
    fun macOsIsUnavailableWhenFrameworkBinaryIsMissing() {
        withTempDir { root ->
            val frameworkDir = root.resolve("Contents/$MACOS_CEF_FRAMEWORK_RELATIVE_PATH")
            assertTrue(frameworkDir.mkdirs())
            assertFalse(
                isJcefAvailable(
                    hasJcefModule = true,
                    osName = "Mac OS X",
                    macFrameworkPath = { frameworkDir.path },
                ),
            )
        }
    }

    @Test
    fun macOsIsAvailableWhenFrameworkBundleAndBinaryExist() {
        withTempDir { root ->
            val javaHome = root.resolve("Contents/Home").apply { assertTrue(mkdirs()) }
            val frameworkDir = root.resolve("Contents/$MACOS_CEF_FRAMEWORK_RELATIVE_PATH").apply { assertTrue(mkdirs()) }
            frameworkDir.resolve(MACOS_CEF_FRAMEWORK_BINARY).writeText("stub")

            assertTrue(
                isJcefAvailable(
                    hasJcefModule = true,
                    osName = "Mac OS X",
                    macFrameworkPath = {
                        resolveMacFrameworkPath(
                            jbrFrameworkPath = { null },
                            javaHome = javaHome.path,
                        )
                    },
                ),
            )
        }
    }

    @Test
    fun macOsIsUnavailableWhenFrameworkPathIsNullOrBlank() {
        assertFalse(isJcefAvailable(hasJcefModule = true, osName = "Mac OS X", macFrameworkPath = { null }))
        assertFalse(isJcefAvailable(hasJcefModule = true, osName = "Mac OS X", macFrameworkPath = { "   " }))
    }

    @Test
    fun nonMacOsDoesNotRequireMacFrameworkBundle() {
        assertTrue(
            isJcefAvailable(
                hasJcefModule = true,
                osName = "Windows 11",
                macFrameworkPath = { error("macOS framework path should not be queried on Windows") },
            ),
        )
        assertTrue(
            isJcefAvailable(
                hasJcefModule = true,
                osName = "Linux",
                macFrameworkPath = { error("macOS framework path should not be queried on Linux") },
            ),
        )
    }

    @Test
    fun missingJcefModuleDisablesJcefOnAllOperatingSystems() {
        assertFalse(isJcefAvailable(hasJcefModule = false, osName = "Mac OS X", macFrameworkPath = { error("unused") }))
        assertFalse(isJcefAvailable(hasJcefModule = false, osName = "Windows 11", macFrameworkPath = { error("unused") }))
        assertFalse(isJcefAvailable(hasJcefModule = false, osName = "Linux", macFrameworkPath = { error("unused") }))
    }

    @Test
    fun resolveMacFrameworkPathPrefersJbrPathAndFallsBackToJavaHome() {
        val explicit = "/Applications/Kyllene.app/Contents/runtime/Contents/$MACOS_CEF_FRAMEWORK_RELATIVE_PATH"
        assertEquals(explicit, resolveMacFrameworkPath(jbrFrameworkPath = { explicit }, javaHome = "/ignored/Home"))

        withTempDir { root ->
            val javaHome = root.resolve("Contents/Home").apply { assertTrue(mkdirs()) }
            val expected = root.resolve("Contents/$MACOS_CEF_FRAMEWORK_RELATIVE_PATH").toPath().normalize().toString()
            assertEquals(expected, resolveMacFrameworkPath(jbrFrameworkPath = { null }, javaHome = javaHome.path))
            assertEquals(expected, resolveMacFrameworkPath(jbrFrameworkPath = { "  " }, javaHome = javaHome.path))
        }

        assertNull(resolveMacFrameworkPath(jbrFrameworkPath = { null }, javaHome = null))
        assertNull(resolveMacFrameworkPath(jbrFrameworkPath = { "" }, javaHome = " "))
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("jcef-availability-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
