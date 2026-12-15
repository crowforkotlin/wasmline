package crow.wasmline.network.ktor

import crow.wasmline.loader.network.WasmlineHttpResponse
import crow.wasmline.loader.network.WasmlineHttpStatus
import crow.wasmline.loader.network.WasmlineNetworkClient
import crow.wasmline.loader.network.WasmlineNetworkSink
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable

/**
 * [WasmlineNetworkClient] implementation backed by Ktor HttpClient.
 *
 * Ktor selects the appropriate engine per platform:
 * - JVM: CIO engine
 * - Android: OkHttp engine
 * - Apple Native: Darwin engine
 * - Linux Native: Curl engine
 * - Windows Native: WinHTTP engine
 * - JS and WasmJS: JavaScript Fetch engine
 *
 * @param client Optional pre-configured [HttpClient] for custom configuration.
 *
 * Date: 2026-08-19
 * Author: crowforkotlin
 */
class KtorNetworkClient internal constructor(private val client: HttpClient, private val maxFetchBytes: Long) : WasmlineNetworkClient {

    constructor(client: HttpClient = defaultKtorHttpClient()) : this(client, DEFAULT_MAX_FETCH_BYTES)

    init {
        require(maxFetchBytes > 0) { "maxFetchBytes must be positive" }
    }

    override suspend fun fetch(url: String): WasmlineHttpResponse = client.prepareGet(url).execute { response ->
        val channel = response.bodyAsChannel()
        val chunks = mutableListOf<ByteArray>()
        var total = 0L
        try {
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            while (true) {
                val maxRead = minOf(buffer.size.toLong(), maxFetchBytes - total + 1L).toInt()
                val byteCount = channel.readAvailable(buffer, 0, maxRead)
                if (byteCount < 0) break
                if (byteCount > 0) {
                    total += byteCount
                    if (total > maxFetchBytes) {
                        throw IllegalStateException(
                            "HTTP response from '$url' exceeded the maximum fetch size of $maxFetchBytes bytes.",
                        )
                    }
                    chunks += buffer.copyOf(byteCount)
                }
            }
            val result = ByteArray(total.toInt())
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(result, destinationOffset = offset)
                offset += chunk.size
            }
            WasmlineHttpResponse(
                statusCode = response.status.value,
                bytes = result,
            )
        } finally {
            channel.cancel()
        }
    }

    override suspend fun fetchTo(url: String, sink: WasmlineNetworkSink): WasmlineHttpStatus = client.prepareGet(url).execute { response ->
        val status = WasmlineHttpStatus(response.status.value)
        val channel = response.bodyAsChannel()
        try {
            if (status.isSuccess) {
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (true) {
                    val byteCount = channel.readAvailable(buffer)
                    if (byteCount < 0) break
                    if (byteCount > 0) sink.write(buffer, offset = 0, byteCount = byteCount)
                }
            }
            status
        } finally {
            channel.cancel()
        }
    }

    private companion object {
        const val STREAM_BUFFER_SIZE: Int = 64 * 1024
        const val DEFAULT_MAX_FETCH_BYTES: Long = 16L * 1024L * 1024L
    }
}

internal fun defaultKtorHttpClient(): HttpClient = HttpClient {
    install(HttpTimeout) {
        connectTimeoutMillis = 30_000L
        requestTimeoutMillis = 120_000L
        socketTimeoutMillis = 60_000L
    }
}

/** Creates a [KtorNetworkClient] as a [WasmlineNetworkClient]. */
fun ktorNetworkClient(client: HttpClient = defaultKtorHttpClient()): WasmlineNetworkClient = KtorNetworkClient(client)
