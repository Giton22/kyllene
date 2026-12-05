package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.chat.AttachmentUploads
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondOk
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GatewayBackupsTest {

    private val home = GatewayUrl.parse("https://gateway.test")
    private val second = GatewayUrl.parse("https://second.gateway.test")

    /** This install ("Test Phone 8") talking to [files]. */
    private class Setup(scope: TestScope, val files: FakeGatewayFiles = FakeGatewayFiles(), engine: MockEngine = files.engine) {
        val install = TestInstall(scope)
        val client = createHttpClient(engine)
        val backups = GatewayBackups(client, AttachmentUploads(client), install.disk, install.codec, install.installs, install.device)

        /** A backup file as [installId] on a device labelled [device] would have written it. */
        fun file(installId: String, device: String = "test-phone-8"): ByteArray = install.codec.encode(
            BackupHeader(appVersion = "1.42.0", platform = "android", device = device, installId = installId, createdAt = "2026-12-01T08:00:00Z"),
            JsonObject(emptyMap()),
        )

        suspend fun mine(): ByteArray = file(install.installs.id())
    }

    private fun name(minute: Int, device: String = "test-phone-8") =
        backupFileName(device, "2026-12-04-11" + minute.toString().padStart(2, '0'))

    @Test
    fun anUploadGoesUpAsAFormThatWontOverwrite() = runTest {
        val setup = Setup(this)
        val bytes = setup.mine()

        val entry = setup.backups.upload(home, bytes, name(15)).value()

        val path = "/home/tester/.kyllene-backups/kyllene-backup-test-phone-8-2026-12-04-1115.json"
        assertEquals(GatewayBackupEntry(name(15), path, bytes.size.toLong(), 1_800_000_060.0, setup.install.codec.readHeader(bytes)), entry)
        assertContentEquals(bytes, setup.files.files.getValue(path).bytes)
        val form = setup.files.uploads.single()
        assertTrue("Content-Disposition: form-data; name=\"path\"\r\nContent-Length: ${path.length}\r\n\r\n$path\r\n" in form, form)
        assertTrue("Content-Disposition: form-data; name=\"overwrite\"\r\nContent-Length: 5\r\n\r\nfalse\r\n" in form, form)
        assertTrue("Content-Disposition: form-data; name=\"file\"; filename=\"${name(15)}\"\r\n" in form, form)
        assertEquals("POST /api/files/upload-stream", setup.files.requests[1])
    }

    @Test
    fun aBackupMadeTheSameMinuteGetsASecondName() = runTest {
        val setup = Setup(this)
        setup.files.put(name(15), setup.mine())

        val entry = setup.backups.upload(home, setup.mine(), name(15)).value()

        assertEquals("kyllene-backup-test-phone-8-2026-12-04-1115-2.json", entry.name)
        assertEquals(setup.files.path(entry.name), entry.path)
        assertEquals(listOf(entry.name, name(15)), setup.files.names())
        assertEquals(2, setup.files.uploads.size)

        // A third the same minute takes the next free name.
        assertEquals("kyllene-backup-test-phone-8-2026-12-04-1115-3.json", setup.backups.upload(home, setup.mine(), name(15)).value().name)
        assertEquals(5, setup.files.uploads.size)
    }

    @Test
    fun oneMinuteHasNamesForNineBackupsThenSaysWhatTheGatewaySaid() = runTest {
        val setup = Setup(this)
        setup.files.put(name(15), setup.mine())
        for (n in 2..GatewayBackups.SAME_MINUTE) setup.files.put(name(15).removeSuffix(".json") + "-$n.json", setup.mine())
        val before = setup.files.uploads.size

        assertEquals(BackupError.Gateway("File already exists"), setup.backups.upload(home, setup.mine(), name(15)).error())
        assertEquals(before + GatewayBackups.SAME_MINUTE, setup.files.uploads.size)
    }

    @Test
    fun aBackupTheGatewayFindsTooLargeSaysSo() = runTest {
        val setup = Setup(this)
        setup.files.uploadFails = HttpStatusCode.PayloadTooLarge

        assertEquals(BackupError.TooLargeForGateway, setup.backups.upload(home, setup.mine(), name(15)).error())
        assertEquals(1, setup.files.uploads.size)
    }

    @Test
    fun anUploadTheGatewayRefusesSaysWhy() = runTest {
        val setup = Setup(this)
        setup.files.uploadFails = HttpStatusCode.Forbidden

        assertEquals(BackupError.Gateway("File is not writable"), setup.backups.upload(home, setup.mine(), name(15)).error())
    }

    @Test
    fun onlyABackupUnderABackupsNameGoesUp() = runTest {
        val setup = Setup(this)

        assertEquals(BackupError.NotABackup, setup.backups.upload(home, setup.mine(), "../notes.json").error())
        assertEquals(BackupError.NotABackup, setup.backups.upload(home, "{}".encodeToByteArray(), name(15)).error())
        assertEquals(emptyList(), setup.files.requests)
    }

    @Test
    fun theListIsTheBackupsNewestFirst() = runTest {
        val setup = Setup(this)
        setup.files.put(name(10), setup.mine())
        setup.files.put("notes.json", "{}".encodeToByteArray())
        setup.files.put(name(12, "test-laptop"), backupFile("{}"))
        setup.files.put("kyllene-backup-test-phone-8.json.upload", ByteArray(3))
        setup.files.put(name(11), setup.mine())
        setup.files.folders += setup.files.path(name(30))

        val listed = setup.backups.list(home).value()

        assertEquals(listOf(name(11), name(12, "test-laptop"), name(10)), listed.map { it.name })
        assertEquals(setup.files.path(name(11)), listed.first().path)
        assertEquals(setup.mine().size.toLong(), listed.first().size)
        assertEquals(1_800_000_300.0, listed.first().mtime)
        assertNull(listed.first().header)
        assertEquals(listOf("GET /api/files", "GET /api/files?path=%2Fhome%2Ftester%2F.kyllene-backups"), setup.files.requests)
    }

    @Test
    fun aGatewayWithNoBackupsFolderHasNone() = runTest {
        val setup = Setup(this)

        assertEquals(emptyList(), setup.backups.list(home).value())
    }

    @Test
    fun aProxysOwnNotFoundOnTheListingIsAFailureNotAnEmptyFolder() = runTest {
        val files = FakeGatewayFiles()
        val engine = MockEngine { request ->
            if (request.url.parameters["path"] != null) {
                respond("<html>Not Found</html>", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "text/html"))
            } else {
                with(files) { answer(request) }
            }
        }
        val setup = Setup(this, files, engine)

        assertIs<BackupError.Gateway>(setup.backups.list(home).error())
    }

    @Test
    fun aProxyThatDoesntForwardTheFilesSaysSo() = runTest {
        val unforwarded = Setup(this)
        unforwarded.files.page = true
        assertEquals(BackupError.FilesNotForwarded, unforwarded.backups.list(home).error())
        assertEquals(BackupError.FilesNotForwarded, unforwarded.backups.upload(home, unforwarded.mine(), name(15)).error())

        // The same when only the listing itself comes back as a page.
        val later = Setup(this)
        later.files.pageForFolders = true
        assertEquals(BackupError.FilesNotForwarded, later.backups.list(home).error())
    }

    @Test
    fun aGatewayThatCantBeReachedSaysWhy() = runTest {
        val setup = Setup(this, engine = MockEngine { throw IllegalStateException("no route to host") })

        assertEquals(BackupError.Gateway("Couldn't reach the gateway's files. Can't reach the gateway: no route to host"), setup.backups.list(home).error())
        assertNull(setup.backups.offer(home))
        setup.backups.prune(home)
    }

    @Test
    fun aWindowsGatewaysFolderUsesItsSeparator() = runTest {
        val setup = Setup(this, FakeGatewayFiles("C:\\Users\\tester", "\\"))

        val entry = setup.backups.upload(home, setup.mine(), name(15)).value()

        assertEquals("C:\\Users\\tester\\.kyllene-backups\\${name(15)}", entry.path)
        assertEquals(listOf(entry.copy(header = null)), setup.backups.list(home).value())
        assertEquals(Unit, setup.backups.delete(home, entry.path).value())
    }

    @Test
    fun eachGatewayIsAskedForItsOwnFolder() = runTest {
        val first = FakeGatewayFiles()
        val other = FakeGatewayFiles("/srv/files")
        val setup = Setup(this, first, MockEngine { request ->
            with(if (request.url.host == "second.gateway.test") other else first) { answer(request) }
        })

        setup.backups.upload(home, setup.mine(), name(15)).value()
        val entry = setup.backups.upload(second, setup.mine(), name(15)).value()

        assertEquals("/srv/files/.kyllene-backups/${name(15)}", entry.path)
        assertEquals(listOf(name(15)), first.names())
        assertEquals(listOf(name(15)), other.names())
    }

    @Test
    fun aDownloadIsTheFile() = runTest {
        val setup = Setup(this)
        setup.files.put(name(10), backupFile("{}"))

        assertContentEquals(backupFile("{}"), setup.backups.download(home, setup.files.path(name(10))).value())
        assertEquals("GET /api/files/download?path=%2Fhome%2Ftester%2F.kyllene-backups%2F${name(10)}", setup.files.requests.single())
        assertEquals(BackupError.Gateway("File not found"), setup.backups.download(home, setup.files.path(name(11))).error())
        // Nothing but a backup is fetched.
        assertEquals(BackupError.NotABackup, setup.backups.download(home, "/home/tester/.ssh/id_ed25519").error())
        assertEquals(2, setup.files.requests.size)
    }

    @Test
    fun aDeleteNamesThePath() = runTest {
        val setup = Setup(this)
        setup.files.put(name(10), setup.mine())
        val path = setup.files.path(name(10))

        assertEquals(Unit, setup.backups.delete(home, path).value())

        assertEquals("""{"path":"$path"}""", setup.files.deletes.single())
        assertEquals("DELETE /api/files", setup.files.requests.single())
        assertEquals(emptyList(), setup.files.names())
        // One already gone is as good, and nothing but a backup is deleted.
        assertEquals(Unit, setup.backups.delete(home, path).value())
        assertEquals(BackupError.NotABackup, setup.backups.delete(home, "/home/tester/.kyllene-backups").error())
        assertEquals(2, setup.files.deletes.size)
    }

    @Test
    fun pruningKeepsThisInstallsNewestTen() = runTest {
        val setup = Setup(this)
        val files = setup.files
        // Older than all of this install's: another device, the same model reinstalled, and one that isn't readable.
        files.put(name(0, "test-laptop"), backupFile("{}"))
        files.put(name(1), setup.file("b3RoZXItaW5zdGFsbA"))
        files.put(name(2), "not json".encodeToByteArray())
        for (minute in 10 until 23) files.put(name(minute), setup.mine())
        files.put(name(40, "test-laptop"), backupFile("{}"))

        setup.backups.prune(home)

        val kept = (13 until 23).map { name(it) }
        assertEquals((kept + name(0, "test-laptop") + name(1) + name(2) + name(40, "test-laptop")).sorted(), files.names())
        assertEquals(listOf(10, 11, 12).map { """{"path":"${files.path(name(it))}"}""" }.toSet(), files.deletes.toSet())
        // Another device's backups aren't even read.
        assertTrue(files.downloads.none { "test-laptop" in it }, files.downloads.toString())

        // A second pass reads nothing again and finds nothing to do.
        val read = files.downloads.size
        setup.backups.prune(home)
        assertEquals(3, files.deletes.size)
        assertEquals(read, files.downloads.size - 1) // only the one that isn't readable is tried again
    }

    @Test
    fun anUploadPrunesAndAPruneThatFailsLeavesItDone() = runTest {
        val setup = Setup(this)
        for (minute in 10 until 20) setup.files.put(name(minute), setup.mine())

        setup.backups.upload(home, setup.mine(), name(30)).value()

        assertEquals(((11 until 20).map { name(it) } + name(30)).sorted(), setup.files.names())

        setup.files.downloadFails = HttpStatusCode.InternalServerError
        val failing = Setup(this, setup.files)
        assertIs<BackupResult.Success<GatewayBackupEntry>>(failing.backups.upload(home, failing.mine(), name(31)))
        assertEquals(11, setup.files.names().size)
    }

    @Test
    fun theOfferIsTheNewestBackupWhenAnotherInstallMadeIt() = runTest {
        val setup = Setup(this)
        assertNull(setup.backups.offer(home))

        setup.files.put(name(5, "test-laptop"), backupFile("{}"))
        setup.files.put(name(10), setup.mine())
        // This install's own is the newest: nothing to offer, and only that one was read.
        assertNull(setup.backups.offer(home))
        assertEquals(listOf(setup.files.path(name(10))), setup.files.downloads)

        // The same model reinstalled counts as another install.
        setup.files.put(name(20), setup.file("b3RoZXItaW5zdGFsbA"))
        val offered = setup.backups.offer(home)
        assertEquals(name(20), offered?.name)
        assertEquals("b3RoZXItaW5zdGFsbA", offered?.header?.installId)
        assertEquals(2, setup.files.downloads.size)

        // Asking doesn't answer; the user's answer does, and then the gateway isn't asked again.
        assertEquals(name(20), setup.backups.offer(home)?.name)
        setup.backups.rememberOffered(home)
        val asked = setup.files.requests.size
        assertNull(setup.backups.offer(home))
        assertEquals(asked, setup.files.requests.size)
    }

    @Test
    fun aNewestBackupThatCantBeReadIsSkippedUpToALimit() = runTest {
        val setup = Setup(this)
        setup.files.put(name(5, "test-laptop"), backupFile("{}"))
        setup.files.put(name(10, "test-laptop"), ByteArray(0))
        setup.files.put(name(11, "test-laptop"), backupFile("{}", formatVersion = 2))

        val offered = setup.backups.offer(home)
        assertEquals(name(5, "test-laptop"), offered?.name)
        assertEquals(3, setup.files.downloads.size)

        // If the newest readable backup behind a corrupt file is this install's own, nothing older is offered.
        val own = Setup(this)
        own.files.put(name(5, "test-laptop"), backupFile("{}"))
        own.files.put(name(10), own.mine())
        own.files.put(name(15, "test-laptop"), "not json".encodeToByteArray())
        assertNull(own.backups.offer(home))
        assertEquals(2, own.files.downloads.size)

        // A run of corrupt files stops at the scan cap rather than downloading everything on the gateway.
        val capped = Setup(this)
        capped.files.put(name(1, "test-laptop"), backupFile("{}"))
        for (minute in 10 until 16) capped.files.put(name(minute, "test-laptop"), ByteArray(0))
        assertNull(capped.backups.offer(home))
        assertEquals(GatewayBackups.OFFER_SCAN_LIMIT, capped.files.downloads.size)
    }

    @Test
    fun deleteFailsOnProxyPagesAndNonGatewayNotFound() = runTest {
        val path = "/home/tester/.kyllene-backups/${name(10)}"
        val htmlOk = Setup(this, engine = MockEngine {
            respond("<html>Sign in</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
        })
        assertEquals(BackupError.FilesNotForwarded, htmlOk.backups.delete(home, path).error())

        val html404 = Setup(this, engine = MockEngine {
            respond("<html>Not Found</html>", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "text/html"))
        })
        assertIs<BackupError.Gateway>(html404.backups.delete(home, path).error())
    }

    @Test
    fun downloadAndDeleteRejectTraversalAndPathsOutsideBackupsFolder() = runTest {
        val setup = Setup(this)
        val file = name(10)
        for (bad in listOf(
            "/home/tester/other/$file",
            "/home/tester/.kyllene-backups/../.kyllene-backups/$file",
            "/home/tester/.kyllene-backups/../../other/$file",
            "C:\\Users\\tester\\other\\$file",
            file,
        )) {
            assertEquals(BackupError.NotABackup, setup.backups.download(home, bad).error(), bad)
            assertEquals(BackupError.NotABackup, setup.backups.delete(home, bad).error(), bad)
        }
        assertEquals(emptyList(), setup.files.requests)
    }

    @Test
    fun theOfferIsRememberedPerGateway() = runTest {
        val install = TestInstall(this)
        fun backups(disk: InMemoryKeyValueStore): GatewayBackups {
            val client = HttpClient(MockEngine { respondOk() })
            return GatewayBackups(client, AttachmentUploads(client), disk, install.codec, install.installs, install.device)
        }
        val first = backups(install.disk)
        assertTrue(first.shouldOffer(home))

        first.rememberOffered(home)
        first.rememberOffered(home)
        assertFalse(first.shouldOffer(home))
        assertTrue(first.shouldOffer(second))
        assertEquals("""["https://gateway.test"]""", install.disk.get("backup.offered.v1"))

        // It's kept on the device, and a reinstall starts over.
        first.rememberOffered(second)
        assertFalse(backups(install.disk).shouldOffer(second))
        assertTrue(backups(InMemoryKeyValueStore()).shouldOffer(home))
    }
}
