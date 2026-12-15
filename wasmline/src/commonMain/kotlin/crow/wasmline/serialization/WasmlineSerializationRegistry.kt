package crow.wasmline.serialization

import crow.wasmline.internal.runtime.WasmlineRuntimeLock

object WasmlineSerializationRegistry {
    private val lock = WasmlineRuntimeLock()
    private val factories = linkedMapOf<String, WasmlineSerializationFactory>(
        WasmlineRawBytesSerializationFactory.id to WasmlineRawBytesSerializationFactory,
        WasmlineProtobufSerializationFactory.id to WasmlineProtobufSerializationFactory,
    )

    /** Registers or replaces [factory] in the current snapshot. */
    fun register(factory: WasmlineSerializationFactory) {
        lock.withLock {
            factories[factory.id] = factory
        }
    }

    fun factoryOrNull(id: String): WasmlineSerializationFactory? = lock.withLock { factories[id] }

    fun requireFactory(id: String): WasmlineSerializationFactory = requireNotNull(factoryOrNull(id)) {
        "No Wasmline serialization factory is registered for '$id'."
    }
}
