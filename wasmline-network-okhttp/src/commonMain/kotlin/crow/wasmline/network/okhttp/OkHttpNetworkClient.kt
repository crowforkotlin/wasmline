package crow.wasmline.network.okhttp

import crow.wasmline.loader.network.WasmlineHttpResponse
import crow.wasmline.loader.network.WasmlineHttpStatus
import crow.wasmline.loader.network.WasmlineNetworkClient
import crow.wasmline.loader.network.WasmlineNetworkSink
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * [WasmlineNetworkClient] implementation backed by OkHttp 5.x.
 *
 * Uses OkHttp's asynchronous callback API and cancels the HTTP call when the
 * caller's coroutine is cancelled.
 *
 * Example:
 * ```kotlin
 * val result = WasmlineLoader.load(
 *     WasmlineLoadRequest(
 *         source = WasmlineSource.RemoteManifestUrl("https://example.com/plugin"),
 *         options = WasmlineLoadOptions(networkClient = OkHttpNetworkClient()),
 *     ),
 * )
 * ```
 *
 * @param client Optional pre-configured [OkHttpClient] for connection pooling,
 *               custom timeouts, interceptors, etc.
 */
class OkHttpNetworkClient internal constructor(private val client: OkHttpClient, private val maxFetchBytes: Long) : WasmlineNetworkClient {

    constructor(client: OkHttpClient = defaultOkHttpClient()) : this(client, DEFAULT_MAX_FETCH_BYTES)

    init {
        require(maxFetchBytes > 0) { "maxFetchBytes must be positive" }
    }

    override suspend fun fetch(url: String): WasmlineHttpResponse = execute(url) { response ->
        val source = response.body.source()
        val out = Buffer()
        var total = 0L
        while (true) {
            val toRead = minOf(STREAM_BUFFER_SIZE.toLong(), maxFetchBytes - total + 1L)
            val read = source.read(out, toRead)
            if (read == -1L) break
            total += read
            if (total > maxFetchBytes) {
                throw IOException("HTTP response from '$url' exceeded the maximum fetch size of $maxFetchBytes bytes.")
            }
        }
        WasmlineHttpResponse(
            statusCode = response.code,
            bytes = out.readByteArray(),
        )
    }

    override suspend fun fetchTo(url: String, sink: WasmlineNetworkSink): WasmlineHttpStatus = execute(url) { response ->
        val status = WasmlineHttpStatus(response.code)
        if (status.isSuccess) {
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            val source = response.body.source()
            while (true) {
                val byteCount = source.read(buffer, 0, buffer.size)
                if (byteCount < 0) break
                if (byteCount > 0) sink.write(buffer, offset = 0, byteCount = byteCount)
            }
        }
        status
    }

    private suspend fun <T> execute(url: String, transform: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder()
            .url(url)
            .build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use(transform)
                        if (continuation.isActive) continuation.resume(result)
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                        if (error is Error) throw error
                    }
                }
            },
        )
    }

    private companion object {
        const val STREAM_BUFFER_SIZE: Int = 64 * 1024
        const val DEFAULT_MAX_FETCH_BYTES: Long = 16L * 1024L * 1024L
    }
}

internal fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .followSslRedirects(false)
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .callTimeout(120, TimeUnit.SECONDS)
    .build()

/**
 * Factory function for creating an [OkHttpNetworkClient].
 */
fun okHttpNetworkClient(client: OkHttpClient = defaultOkHttpClient()): WasmlineNetworkClient = OkHttpNetworkClient(client)
