package crow.wasmline.test.plugin

import crow.wasmline.test.contract.CrossModuleService

/**
 * Implementation of [CrossModuleService] declared in the plugin module while
 * the service contract comes from the `:contract` dependency module.
 */
class CrossModuleServiceImpl : CrossModuleService {
    override fun echo(message: String): String = "cross-module:$message"
}
