package crow.wasmline.network.okhttp

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okio.IOException
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OkHttpNetworkClientTest {

    @Test
    fun defaultClientDisablesSslRedirectsAndConfiguresTimeouts() {
        val client = defaultOkHttpClient()
        assertFalse(client.followSslRedirects)
        assertEquals(30_000, client.connectTimeoutMillis)
        assertEquals(60_000, client.readTimeoutMillis)
        assertEquals(120_000, client.callTimeoutMillis)
    }

    @Test
    fun fetchEnforcesMaximumByteLimit() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val payload = ByteArray(128) { it.toByte() }
        server.createContext("/data") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
            exchange.close()
        }
        server.start()
        val client = defaultOkHttpClient()
        try {
            val url = "http://127.0.0.1:${server.address.port}/data"
            val ok = OkHttpNetworkClient(client, maxFetchBytes = 128).fetch(url)
            assertEquals(200, ok.statusCode)
            assertContentEquals(payload, ok.bytes)

            val failure = assertFailsWith<IOException> {
                OkHttpNetworkClient(client, maxFetchBytes = 64).fetch(url)
            }
            assertTrue(failure.message.orEmpty().contains("maximum fetch size"))
        } finally {
            server.stop(0)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun fetchToResumesCoroutineWhenSinkThrowsError() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/data") { exchange ->
            exchange.sendResponseHeaders(200, 4)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3, 4)) }
            exchange.close()
        }
        server.start()
        val client = defaultOkHttpClient()
        try {
            val url = "http://127.0.0.1:${server.address.port}/data"
            val failure = assertFailsWith<AssertionError> {
                OkHttpNetworkClient(client).fetchTo(url) { _, _, _ ->
                    throw AssertionError("simulated-fatal-sink-error")
                }
            }
            assertEquals("simulated-fatal-sink-error", failure.message)
        } finally {
            server.stop(0)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
