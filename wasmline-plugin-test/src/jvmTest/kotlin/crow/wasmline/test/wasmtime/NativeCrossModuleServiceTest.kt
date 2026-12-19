package crow.wasmline.test.wasmtime

import crow.wasmline.link
import crow.wasmline.test.contract.CrossModuleService
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Regression coverage for a service contract declared in another module.
 *
 * The guest compiler plugin resolves [CrossModuleService] from the `:contract`
 * klib and regenerates its bridge in the plugin module; `wasmlineAssembleDebug`
 * must still compile and bind the contract successfully.
 */
class NativeCrossModuleServiceTest {

    /** Calls a service whose contract comes from a separate Gradle module. */
    @Test
    fun callsCrossModuleService() {
        NativePluginTestSupport.withLoadedPlugin { wasmline ->
            val service = wasmline.link<CrossModuleService>()
            assertEquals("cross-module:ping", service.echo("ping"))
        }
    }
}
