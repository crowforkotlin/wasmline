package crow.wasmline.internal.runtime

/**
 * Executes a critical section on the single-threaded Wasm WASI guest.
 *
 * Date: 2026-12-15
 * Author: crowforkotlin
 */
internal actual class WasmlineRuntimeLock {
    actual fun <T> withLock(block: () -> T): T = block()
}
