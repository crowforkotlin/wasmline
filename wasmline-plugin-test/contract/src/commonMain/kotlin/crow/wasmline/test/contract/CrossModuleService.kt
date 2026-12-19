package crow.wasmline.test.contract

import crow.wasmline.WasmlineService

/**
 * Service contract living in a separate Gradle module.
 *
 * The compiler plugin must handle contracts loaded from a dependency klib as
 * well as contracts declared in the module that contains the bind/link calls.
 */
interface CrossModuleService : WasmlineService {
    fun echo(message: String): String
}
