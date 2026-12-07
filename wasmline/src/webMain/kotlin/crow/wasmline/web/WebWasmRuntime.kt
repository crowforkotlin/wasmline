package crow.wasmline.web

/** Failure raised by the web WebAssembly runtime wrappers. */
internal open class WebWasmException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Marks a completed wasm call whose produced result shape or type does not
 * match the caller-declared result ABI.
 *
 * The web binding contract cannot reflect a function signature, so a wrong
 * `rawAbi`/`CoreWasmSessionOptions.exportSignatures` entry is a caller
 * declaration error rather than a guest trap. The category stays inside
 * `webMain`; the type extends [WebWasmException], so every existing wrapper
 * call site keeps its behavior.
 */
internal class WebWasmResultAbiException(val mismatch: WebWasmResultMismatch, message: String) : WebWasmException(message)

/**
 * Shared entry point to the `WebAssembly` JS API.
 *
 * Compilation and instantiation are funneled through this object so shared
 * code never calls the binding primitives directly, and every failure
 * surfaces as a [WebWasmException] carrying the failed stage.
 *
 * Date: 2026-07-29
 * Author: crowforkotlin
 */
internal object WebWasmRuntime {

    fun compile(binary: ByteArray): WebWasmModule = runStage("compilation") {
        require(binary.isNotEmpty()) { "Wasm binary is empty." }
        webCompileWasm(binary)
    }

    fun instantiate(module: WebWasmModule, imports: WebJsObject): WebWasmInstanceHandle = runStage("instantiation") {
        WebWasmInstanceHandle(webInstantiateWasm(module, imports))
    }

    fun instantiate(module: WebWasmModule, imports: WebWasmImportsBuilder): WebWasmInstanceHandle = instantiate(module, imports.build())

    private inline fun <T> runStage(stage: String, block: () -> T): T = try {
        block()
    } catch (failure: WebWasmException) {
        throw failure
    } catch (failure: Throwable) {
        throw WebWasmException("WebAssembly $stage failed: ${failure.message ?: failure}", failure)
    }
}

/**
 * Wrapper around a live `WebAssembly.Instance`.
 *
 * Exported functions and memories are handed out as small typed handles
 * instead of raw JS values.
 *
 * Date: 2026-07-29
 * Author: crowforkotlin
 */
internal class WebWasmInstanceHandle internal constructor(private val instance: WebWasmInstance) {
    val exports: WebJsObject = webExportsOf(instance)

    fun functionOrNull(name: String): WebWasmFunction? {
        val value = webObjectRead(exports, name) ?: return null
        return if (webIsFunction(value)) WebWasmFunction(name, value) else null
    }

    fun function(name: String): WebWasmFunction = functionOrNull(name)
        ?: throw WebWasmException("Export '$name' is missing or is not a function.")

    fun memoryOrNull(name: String = DEFAULT_MEMORY_EXPORT): WebWasmMemory? {
        val value = webObjectRead(exports, name) ?: return null
        return if (webIsWasmMemory(value)) WebWasmMemory(value) else null
    }

    fun memory(name: String = DEFAULT_MEMORY_EXPORT): WebWasmMemory = memoryOrNull(name)
        ?: throw WebWasmException("Export '$name' is missing or is not a WebAssembly.Memory.")

    private companion object {
        const val DEFAULT_MEMORY_EXPORT = "memory"
    }
}

/**
 * Invoker for a single exported wasm function.
 *
 * Arguments and results travel as [WebWasmValue], so call sites declare
 * the expected result types explicitly instead of guessing from raw numbers.
 *
 * Date: 2026-07-29
 * Author: crowforkotlin
 */
internal class WebWasmFunction internal constructor(private val name: String, private val function: WebJsValue) {
    /**
     * Invokes the export with [args] and decodes the produced values against
     * [resultTypes].
     *
     * Argument count and type are validated against the declared signature by
     * `CoreWasmSessionImpl` before this layer runs, so a caller mistake never
     * reaches the guest. Result decoding raises [WebWasmResultAbiException]
     * when the completed call's values disagree with the declared result ABI.
     */
    fun invoke(args: List<WebWasmValue> = emptyList(), resultTypes: List<WebWasmType> = emptyList()): List<WebWasmValue> {
        val encodedArgs = webArrayOf(args.map(WebWasmValueCodec::encode))
        val result = when (val outcome = webCallFunctionSafely(function, encodedArgs)) {
            is WebWasmCallOutcome.Success -> outcome.value

            is WebWasmCallOutcome.Failure -> throw WebWasmException(
                "Invocation of wasm export '$name' failed: ${outcome.message}",
            )
        }
        return WebWasmValueCodec.decodeResults(result, resultTypes)
    }
}

/**
 * Byte-level accessor for a `WebAssembly.Memory` export.
 *
 * A fresh view is created per operation because `memory.buffer` is detached
 * and replaced whenever the module grows its memory.
 *
 * Date: 2026-07-29
 * Author: crowforkotlin
 */
internal class WebWasmMemory internal constructor(private val memory: WebJsValue) {
    val byteSize: Long get() = webMemoryByteSize(memory)

    val pageCount: Long get() = byteSize / WASM_PAGE_SIZE

    fun read(pointer: Int, length: Int): ByteArray {
        require(length >= 0) { "WebAssembly memory length must not be negative." }
        requireValidRange(pointer, length)
        return ByteArray(length).also { destination ->
            readInto(destination, 0, pointer, length)
        }
    }

    fun readInto(destination: ByteArray, destinationOffset: Int, pointer: Int, length: Int) {
        requireArrayRange(destination.size, destinationOffset, length)
        requireValidRange(pointer, length)
        if (length == 0) return
        webBytesCopyOut(webMemoryBytes(memory, pointer, length), destination, destinationOffset)
    }

    fun write(pointer: Int, bytes: ByteArray) {
        writeFrom(bytes, 0, pointer, bytes.size)
    }

    fun writeFrom(source: ByteArray, sourceOffset: Int, pointer: Int, length: Int) {
        requireArrayRange(source.size, sourceOffset, length)
        requireValidRange(pointer, length)
        if (length == 0) return
        webBytesCopyIn(webMemoryBytes(memory, pointer, length), source, sourceOffset)
    }

    fun readText(pointer: Int, length: Int): String = read(pointer, length).decodeToString()

    /** Returns whether [pointer]/[length] address bytes inside the current linear memory. */
    fun isValidRange(pointer: Int, length: Int): Boolean {
        val size = byteSize
        return pointer >= 0 && length >= 0 &&
            pointer.toLong() <= size && length.toLong() <= size - pointer.toLong()
    }

    fun grow(deltaPages: Int): Long {
        require(deltaPages >= 0) { "WebAssembly memory growth must not be negative." }
        return webMemoryGrow(memory, deltaPages)
    }

    private fun requireValidRange(pointer: Int, length: Int) {
        require(isValidRange(pointer, length)) {
            "WebAssembly memory range pointer=$pointer length=$length exceeds size=$byteSize."
        }
    }

    private fun requireArrayRange(size: Int, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= size && length <= size - offset) {
            "ByteArray range offset=$offset length=$length exceeds size=$size."
        }
    }

    /**
     * Defines the Core WebAssembly linear-memory page size.
     *
     * Date: 2026-08-25
     * Author: crowforkotlin
     */
    private companion object {
        /** Number of bytes in one Core WebAssembly memory page. */
        const val WASM_PAGE_SIZE = 65_536L
    }
}
