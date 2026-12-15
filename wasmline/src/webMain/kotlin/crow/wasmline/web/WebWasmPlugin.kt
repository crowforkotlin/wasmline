package crow.wasmline.web

import crow.wasmline.WasmlineLog
import crow.wasmline.internal.protocol.WasmlineResponseCodec
import crow.wasmline.invocation.WasmlineErrorCode
import crow.wasmline.invocation.WasmlineFailure

/**
 * Live wasm plugin module driven by the web bindings toolkit.
 *
 * Owns the full host communication flow for one instantiated module:
 * - WASI preview1 shims (`fd_write`, `random_get`, `clock_time_get`)
 * - the `env.bridge_*` imports used by the Wasmline wasm-side bridge
 * - inbound calls through `__wasmline_wasi_entry`
 * - outbound calls routed to the host dispatcher
 *
 * All payloads cross the boundary as raw ByteArray; linear memory access
 * goes through [WebWasmMemory] so no interop leaks out of this class.
 *
 * Date: 2026-07-29
 * Author: crowforkotlin
 */
internal class WebWasmPlugin(binary: ByteArray) {

    private var dispatcher: ((String, ByteArray) -> ByteArray)? = null
    private var memory: WebWasmMemory? = null
    private var closed = false
    private val entryFunction: WebWasmFunction

    private val invocation = WebWasmInvocationState()

    init {
        val module = WebWasmRuntime.compile(binary)
        val instance = WebWasmRuntime.instantiate(module, buildImports())
        memory = instance.memory()
        instance.function(INIT_EXPORT).invoke()
        entryFunction = instance.function(ENTRY_EXPORT)
    }

    /** Sets the outbound dispatcher for WASI host calls. */
    fun setDispatcher(dispatcher: (String, ByteArray) -> ByteArray) {
        this.dispatcher = dispatcher
    }

    /**
     * Calls the wasm entry function with action and payload.
     *
     * A nested call on the same module is answered with
     * [WasmlineErrorCode.REENTRANT_CALL] instead of silently overwriting the
     * outer invocation state, matching the native backend.
     */
    fun call(action: String, payload: ByteArray): ByteArray {
        if (closed) {
            return WasmlineResponseCodec.encodeFailure(
                WasmlineFailure(
                    code = WasmlineErrorCode.SESSION_CLOSED,
                    message = "WebAssembly plugin is closed.",
                ),
            )
        }
        invocation.begin(action, payload)?.let { return it }
        return try {
            entryFunction.invoke(
                args = listOf(
                    WebWasmValue.I32(invocation.inboundSize(0)),
                    WebWasmValue.I32(invocation.inboundSize(1)),
                ),
            )
            val response = invocation.end()
            if (response.isEmpty()) {
                WasmlineResponseCodec.encodeFailure(
                    WasmlineFailure(
                        code = WasmlineErrorCode.RESPONSE_MISSING,
                        message = "WebAssembly guest did not write a Wasmline response.",
                    ),
                )
            } else {
                response
            }
        } catch (error: Throwable) {
            invocation.end()
            WasmlineResponseCodec.encodeFailure(
                WasmlineFailure(
                    code = WasmlineErrorCode.CORE_TRAP,
                    message = error.message ?: "WebAssembly guest call failed.",
                ),
            )
        }
    }

    fun close() {
        closed = true
        dispatcher = null
        memory = null
        invocation.reset()
    }

    /** Builds the import object with all necessary WASI and bridge functions. */
    private fun buildImports(): WebJsObject = WebWasmImportsBuilder()
        .function(
            module = WASI_MODULE,
            name = "fd_write",
            paramTypes = listOf(WebWasmType.I32, WebWasmType.I32, WebWasmType.I32, WebWasmType.I32),
            resultTypes = listOf(WebWasmType.I32),
        ) { args ->
            listOf(
                WebWasmValue.I32(
                    wasiFdWrite(
                        fd = args[0].i32(),
                        iovsPointer = args[1].i32(),
                        iovsCount = args[2].i32(),
                        writtenPointer = args[3].i32(),
                    ),
                ),
            )
        }
        .function(
            module = WASI_MODULE,
            name = "random_get",
            paramTypes = listOf(WebWasmType.I32, WebWasmType.I32),
            resultTypes = listOf(WebWasmType.I32),
        ) { args ->
            listOf(WebWasmValue.I32(wasiRandomGet(args[0].i32(), args[1].i32())))
        }
        .function(
            module = WASI_MODULE,
            name = "clock_time_get",
            paramTypes = listOf(WebWasmType.I32, WebWasmType.I64, WebWasmType.I32),
            resultTypes = listOf(WebWasmType.I32),
        ) { args ->
            listOf(WebWasmValue.I32(wasiClockTimeGet(args[0].i32(), args[2].i32())))
        }
        .function(
            module = ENV_MODULE,
            name = "bridge_inbound_get_size",
            paramTypes = listOf(WebWasmType.I32),
            resultTypes = listOf(WebWasmType.I32),
        ) { args ->
            listOf(WebWasmValue.I32(invocation.inboundSize(args[0].i32())))
        }
        .function(
            module = ENV_MODULE,
            name = "bridge_inbound_copy_params",
            paramTypes = listOf(WebWasmType.I32, WebWasmType.I32, WebWasmType.I32),
            resultTypes = emptyList(),
        ) { args ->
            val copied = invocation.inboundCopy(args[0].i32(), args[2].i32())
            if (copied.isNotEmpty()) requireMemory().write(args[1].i32(), copied)
            emptyList()
        }
        .function(
            module = ENV_MODULE,
            name = "bridge_inbound_set_response",
            paramTypes = listOf(WebWasmType.I32, WebWasmType.I32),
            resultTypes = emptyList(),
        ) { args ->
            val length = args[1].i32()
            if (length < 0 || length > MAX_RESPONSE_BYTES) {
                throw WebWasmException("Wasmline response exceeds the supported $MAX_RESPONSE_BYTES-byte limit.")
            }
            invocation.setResponse(if (length == 0) EMPTY else requireMemory().read(args[0].i32(), length))
            emptyList()
        }
        .function(
            module = ENV_MODULE,
            name = "bridge_outbound_call_host",
            paramTypes = listOf(
                WebWasmType.I32,
                WebWasmType.I32,
                WebWasmType.I32,
                WebWasmType.I32,
                WebWasmType.I32,
                WebWasmType.I32,
            ),
            resultTypes = listOf(WebWasmType.I32),
        ) { args ->
            val status = outboundCallHost(
                actionPointer = args[0].i32(),
                actionLength = args[1].i32(),
                payloadPointer = args[2].i32(),
                payloadLength = args[3].i32(),
                outPointer = args[4].i32(),
                outCapacity = args[5].i32(),
            )
            listOf(WebWasmValue.I32(status))
        }
        .function(
            module = ENV_MODULE,
            name = "bridge_outbound_get_response",
            paramTypes = listOf(WebWasmType.I32),
            resultTypes = emptyList(),
        ) { args ->
            requireMemory().write(args[0].i32(), invocation.overflowResponse())
            emptyList()
        }
        .build()

    /** Writes WASI stdout/stderr using the fd_write shim and returns a WASI errno. */
    private fun wasiFdWrite(fd: Int, iovsPointer: Int, iovsCount: Int, writtenPointer: Int): Int {
        if (fd != STDOUT_FD && fd != STDERR_FD) return WASI_ERRNO_BADF
        if (iovsCount < 0) return WASI_ERRNO_INVAL
        val iovecBytes = iovsCount.toLong() * IOVEC_SIZE
        val memory = requireMemory()
        if (iovecBytes > Int.MAX_VALUE || !memory.isValidRange(iovsPointer, iovecBytes.toInt())) return WASI_ERRNO_INVAL
        val iovecs = if (iovsCount == 0) EMPTY else memory.read(iovsPointer, iovecBytes.toInt())

        var total = 0L
        for (index in 0 until iovsCount) {
            val pointer = iovecs.readI32Le(index * IOVEC_SIZE)
            val length = iovecs.readI32Le(index * IOVEC_SIZE + 4)
            if (length < 0) return WASI_ERRNO_INVAL
            if (length > 0 && !memory.isValidRange(pointer, length)) return WASI_ERRNO_INVAL
            total += length
            if (total > Int.MAX_VALUE) return WASI_ERRNO_INVAL
        }
        if (!memory.isValidRange(writtenPointer, 4)) return WASI_ERRNO_INVAL
        memory.write(writtenPointer, total.toInt().toLeBytes())

        val bufferedSize = minOf(total, MAX_LOG_BYTES.toLong()).toInt()
        if (bufferedSize > 0) {
            val merged = ByteArray(bufferedSize)
            var cursor = 0
            for (index in 0 until iovsCount) {
                if (cursor >= bufferedSize) break
                val pointer = iovecs.readI32Le(index * IOVEC_SIZE)
                val length = iovecs.readI32Le(index * IOVEC_SIZE + 4)
                if (length > 0) {
                    val toRead = minOf(length, bufferedSize - cursor)
                    val span = memory.read(pointer, toRead)
                    span.copyInto(merged, cursor)
                    cursor += toRead
                }
            }

            val text = merged.decodeToString().trimEnd()
            if (text.isNotEmpty()) {
                val log = WasmlineLog.logger
                when {
                    fd == STDERR_FD && log != null -> log.error(text)
                    log != null -> log.info(text)
                    else -> println(text)
                }
            }
        }
        return WASI_ERRNO_SUCCESS
    }

    /** Writes a WASI `clock_time_get` timestamp in nanoseconds and returns a WASI errno. */
    private fun wasiClockTimeGet(clockId: Int, timePointer: Int): Int {
        val nanos = when (clockId) {
            WASI_CLOCK_REALTIME -> webNowMillis().toLong() * NANOS_PER_MILLI
            WASI_CLOCK_MONOTONIC -> (webMonotonicMillis() * NANOS_PER_MILLI).toLong()
            else -> return WASI_ERRNO_INVAL
        }
        val memory = requireMemory()
        if (!memory.isValidRange(timePointer, 8)) return WASI_ERRNO_INVAL
        memory.write(timePointer, nanos.toLeBytes())
        return WASI_ERRNO_SUCCESS
    }

    /** Fills one WASI `random_get` destination in Web Crypto sized chunks. */
    private fun wasiRandomGet(pointer: Int, length: Int): Int {
        if (length < 0) return WASI_ERRNO_INVAL
        val memory = requireMemory()
        if (!memory.isValidRange(pointer, length)) return WASI_ERRNO_INVAL
        var offset = 0
        while (offset < length) {
            val chunkSize = minOf(length - offset, MAX_RANDOM_CHUNK)
            val target = pointer + offset
            if (target < 0 || !memory.isValidRange(target, chunkSize)) return WASI_ERRNO_INVAL
            memory.write(target, webSecureRandomBytes(chunkSize))
            offset += chunkSize
        }
        return WASI_ERRNO_SUCCESS
    }

    /** Invokes the host dispatcher with action/payload; handles overflow responses. */
    private fun outboundCallHost(
        actionPointer: Int,
        actionLength: Int,
        payloadPointer: Int,
        payloadLength: Int,
        outPointer: Int,
        outCapacity: Int,
    ): Int {
        val memory = requireMemory()

        val action = memory.readText(actionPointer, actionLength)
        val payload = memory.read(payloadPointer, payloadLength)
        val response = try {
            val currentDispatcher = dispatcher
            if (currentDispatcher == null) {
                WasmlineResponseCodec.encodeFailure(
                    WasmlineFailure(
                        code = WasmlineErrorCode.ACTION_NOT_BOUND,
                        message = "No Wasmline outbound action is bound.",
                    ),
                )
            } else {
                currentDispatcher(action, payload)
            }
        } catch (error: Throwable) {
            WasmlineResponseCodec.encodeFailure(
                WasmlineFailure(
                    code = WasmlineErrorCode.HANDLER_FAILED,
                    message = error.message ?: "Wasmline outbound action handler failed.",
                ),
            )
        }

        return if (response.size <= outCapacity) {
            invocation.setOverflow(EMPTY)
            memory.write(outPointer, response)
            response.size
        } else {
            invocation.setOverflow(response)
            -response.size
        }
    }

    /** Returns the plugin's linear memory instance. */
    private fun requireMemory(): WebWasmMemory = checkNotNull(memory) { "Plugin memory is not initialized yet." }

    /** Constants used across the plugin lifecycle. */
    private companion object {
        val EMPTY = ByteArray(0)
        const val WASI_MODULE = "wasi_snapshot_preview1"
        const val ENV_MODULE = "env"
        const val INIT_EXPORT = "__wasmline_wasi_init"
        const val ENTRY_EXPORT = "__wasmline_wasi_entry"
        const val IOVEC_SIZE = 8
        const val STDOUT_FD = 1
        const val STDERR_FD = 2
        const val WASI_ERRNO_SUCCESS = 0
        const val WASI_ERRNO_BADF = 8
        const val WASI_ERRNO_INVAL = 28
        const val WASI_CLOCK_REALTIME = 0
        const val WASI_CLOCK_MONOTONIC = 1
        const val MAX_LOG_BYTES = 64 * 1024
        const val MAX_RESPONSE_BYTES = 64 * 1024 * 1024
        const val MAX_RANDOM_CHUNK = 65_536
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** Returns the i32 value wrapped in this [WebWasmValue]. */
private fun WebWasmValue.i32(): Int = (this as WebWasmValue.I32).value

/** Reads a little-endian 32-bit integer from the buffer. */
private fun ByteArray.readI32Le(offset: Int): Int = (this[offset].toInt() and 0xFF) or
    ((this[offset + 1].toInt() and 0xFF) shl 8) or
    ((this[offset + 2].toInt() and 0xFF) shl 16) or
    ((this[offset + 3].toInt() and 0xFF) shl 24)

/** Converts an int to a 4-byte little-endian array. */
private fun Int.toLeBytes(): ByteArray = ByteArray(4) { index -> (this shr (index * 8)).toByte() }

/** Converts a long to an 8-byte little-endian array. */
private fun Long.toLeBytes(): ByteArray = ByteArray(8) { index -> (this shr (index * 8)).toByte() }
