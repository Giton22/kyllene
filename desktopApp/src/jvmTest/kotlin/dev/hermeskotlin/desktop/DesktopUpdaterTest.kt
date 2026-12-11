package dev.hermeskotlin.desktop

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class DesktopUpdaterTest {
    @Test fun retryReplacesTheEntirePartialDownload() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val name = "${UUID.randomUUID()}.txt"
        val target = File(System.getProperty("java.io.tmpdir"), "herald-update/$name")
        val part = File(target.path + ".part")
        try {
            server.createContext("/") { exchange ->
                exchange.sendResponseHeaders(200, 3)
                exchange.responseBody.use { it.write("new".toByteArray()) }
            }
            server.start()
            part.parentFile.mkdirs()
            part.writeText("old partial data")
            val file = DesktopUpdater.download("http://127.0.0.1:${server.address.port}/$name")
            assertEquals("new", file.readText())
        } finally {
            server.stop(0)
            part.delete()
            target.delete()
        }
    }
}
