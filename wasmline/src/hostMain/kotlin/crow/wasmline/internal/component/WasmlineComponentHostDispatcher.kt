package crow.wasmline.internal.component

import crow.wasmline.WasmlineComponentFunctionId
import crow.wasmline.WasmlineComponentHostAdapter
import crow.wasmline.WasmlineComponentHostRegistry
import crow.wasmline.WasmlineComponentInterfaceId
import crow.wasmline.WasmlineComponentResourceId
import crow.wasmline.WasmlineComponentResourceOrigin
import crow.wasmline.WasmlineComponentValue
import crow.wasmline.internal.invocation.WasmlineTypedInvocationCodec
import crow.wasmline.internal.runtime.WasmlineRuntimeLock
import crow.wasmline.invocation.WasmlineCallResult
import crow.wasmline.invocation.WasmlineErrorCode
import crow.wasmline.invocation.WasmlineFailure

/**
 * Dispatches typed Component Model host imports to an immutable registry.
 *
 * JVM-callable typed Component host dispatcher.
 *
 * Native bridges pass exact Component identifiers separately and exchange only
 * typed-value frames with this object. A null return is reserved for a missing
 * adapter so native code can preserve the canonical missing-adapter error.
 *
 * Date: 2026-08-07
 * Author: crowforkotlin
 */
internal class WasmlineComponentHostDispatcher(private val registry: WasmlineComponentHostRegistry) {
    private val lock = WasmlineRuntimeLock()
    private val hostResources = linkedMapOf<UInt, HostResourceEntry>()
    private var nextRepresentation = 1u

    fun createResource(resourceId: WasmlineComponentResourceId, implementation: Any): UInt = lock.withLock {
        check(resourceId in registry.resources) { "Component Host resource type is not registered: $resourceId." }
        check(nextRepresentation != 0u) { "Component Host resource representation space is exhausted." }
        val representation = nextRepresentation++
        hostResources[representation] = HostResourceEntry(resourceId, implementation)
        representation
    }

    fun bindResourceReference(representation: UInt, reference: WasmlineComponentValue.ResourceValue) = lock.withLock {
        val entry = hostResources[representation] ?: error("Component Host resource representation is not registered.")
        check(entry.reference == null) { "Component Host resource representation is already bound." }
        check(reference.origin == WasmlineComponentResourceOrigin.HOST) { "Host resource carrier must have HOST origin." }
        hostResources[representation] = entry.copy(reference = reference)
    }

    fun discardResource(representation: UInt) {
        lock.withLock { hostResources.remove(representation) }
    }

    fun releaseResources(): Int {
        val snapshot = lock.withLock {
            hostResources.values.toList().also { hostResources.clear() }
        }
        snapshot.forEach(::dropResourceEntryIgnoringFailure)
        return snapshot.size
    }

    fun activeResourceCount(): Int = lock.withLock { hostResources.size }

    @Suppress("unused")
    fun dispatch(interfaceName: String, functionName: String, arguments: ByteArray): ByteArray? = try {
        if (functionName.startsWith("[resource-drop]")) {
            val resourceName = functionName.removePrefix("[resource-drop]")
            val decoded = WasmlineTypedInvocationCodec.decodeComponentArguments(arguments)
            val representation = (decoded as? WasmlineCallResult.Success)?.value?.singleOrNull()
                ?.let { it as? WasmlineComponentValue.U32 }?.value
                ?: return encode(
                    WasmlineCallResult.Failure(
                        WasmlineFailure(WasmlineErrorCode.COMPONENT_RESOURCE_INVALID, "Host resource drop representation is invalid."),
                    ),
                )
            val removed = lock.withLock { hostResources.remove(representation) }
            if (removed == null || removed.id.interfaceId.value != interfaceName || removed.id.resourceName != resourceName) {
                if (removed != null) lock.withLock { hostResources[representation] = removed }
                return encode(
                    WasmlineCallResult.Failure(
                        WasmlineFailure(WasmlineErrorCode.COMPONENT_RESOURCE_INVALID, "Host resource is stale or has the wrong type."),
                    ),
                )
            }
            return encode(dropResourceEntry(removed))
        }
        val functionId = try {
            WasmlineComponentFunctionId.of(WasmlineComponentInterfaceId.of(interfaceName), functionName)
        } catch (error: IllegalArgumentException) {
            return encode(
                WasmlineCallResult.Failure(
                    WasmlineFailure(
                        code = WasmlineErrorCode.HANDLER_FAILED,
                        message = error.message ?: "Component host identifiers are invalid.",
                    ),
                ),
            )
        }
        val adapter = registry.lookup(functionId)
        val result = when (val decoded = WasmlineTypedInvocationCodec.decodeComponentArguments(arguments)) {
            is WasmlineCallResult.Failure -> decoded

            is WasmlineCallResult.Success -> if (adapter != null) {
                invokeAdapter(adapter, decoded.value)
            } else {
                invokeResourceMethod(interfaceName, functionName, decoded.value) ?: return null
            }
        }
        encode(result)
    } catch (error: Throwable) {
        encodeFallbackFailure(
            WasmlineFailure(
                code = WasmlineErrorCode.HANDLER_FAILED,
                message = error.message ?: "Typed Component host dispatcher failed.",
            ),
        )
    }

    private fun invokeResourceMethod(
        interfaceName: String,
        functionName: String,
        arguments: List<WasmlineComponentValue>,
    ): WasmlineCallResult<List<WasmlineComponentValue>>? {
        if (!functionName.startsWith("[method]")) return null
        val qualified = functionName.removePrefix("[method]")
        val resourceName = qualified.substringBefore('.', missingDelimiterValue = "")
        val methodName = qualified.substringAfter('.', missingDelimiterValue = "")
        if (resourceName.isEmpty() || methodName.isEmpty()) return null
        val reference = arguments.firstOrNull() as? WasmlineComponentValue.ResourceValue ?: return null
        val entry = lock.withLock {
            hostResources.values.firstOrNull {
                it.id.interfaceId.value == interfaceName &&
                    it.id.resourceName == resourceName &&
                    it.reference?.sameIdentity(reference) == true
            }
        } ?: return WasmlineCallResult.Failure(
            WasmlineFailure(WasmlineErrorCode.COMPONENT_RESOURCE_INVALID, "Host resource is stale or has the wrong type."),
        )
        val binding = registry.resources.getValue(entry.id)
        val method = binding.methods[methodName] ?: return null
        return try {
            method(entry.implementation, arguments.drop(1))
        } catch (error: Throwable) {
            WasmlineCallResult.Failure(
                WasmlineFailure(WasmlineErrorCode.HANDLER_FAILED, error.message ?: "Host resource method failed."),
            )
        }
    }

    private data class HostResourceEntry(
        val id: WasmlineComponentResourceId,
        val implementation: Any,
        val reference: WasmlineComponentValue.ResourceValue? = null,
    )

    private fun WasmlineComponentValue.ResourceValue.sameIdentity(other: WasmlineComponentValue.ResourceValue): Boolean =
        instanceKey == other.instanceKey &&
            typeId == other.typeId &&
            handleId == other.handleId &&
            generation == other.generation &&
            origin == other.origin

    private fun dropResourceEntry(entry: HostResourceEntry): WasmlineCallResult<List<WasmlineComponentValue>> = try {
        registry.resources.getValue(entry.id).drop(entry.implementation)
        WasmlineCallResult.Success(emptyList())
    } catch (error: Throwable) {
        WasmlineCallResult.Failure(
            WasmlineFailure(WasmlineErrorCode.HANDLER_FAILED, error.message ?: "Host resource drop failed."),
        )
    }

    private fun dropResourceEntryIgnoringFailure(entry: HostResourceEntry) {
        try {
            registry.resources.getValue(entry.id).drop(entry.implementation)
        } catch (_: Exception) {
            // Instance teardown must continue after user cleanup failures.
        }
    }

    private fun invokeAdapter(
        adapter: WasmlineComponentHostAdapter,
        arguments: List<WasmlineComponentValue>,
    ): WasmlineCallResult<List<WasmlineComponentValue>> = try {
        adapter.invoke(arguments)
    } catch (error: Throwable) {
        WasmlineCallResult.Failure(
            WasmlineFailure(
                code = WasmlineErrorCode.HANDLER_FAILED,
                message = error.message ?: "Typed Component host adapter failed.",
            ),
        )
    }

    private fun encode(result: WasmlineCallResult<List<WasmlineComponentValue>>): ByteArray =
        when (val encoded = WasmlineTypedInvocationCodec.encodeComponentResult(result)) {
            is WasmlineCallResult.Success -> encoded.value
            is WasmlineCallResult.Failure -> encodeFallbackFailure(encoded.failure)
        }

    private fun encodeFallbackFailure(failure: WasmlineFailure): ByteArray =
        when (val encoded = WasmlineTypedInvocationCodec.encodeComponentResult(WasmlineCallResult.Failure(failure))) {
            is WasmlineCallResult.Success -> encoded.value

            is WasmlineCallResult.Failure -> when (
                val minimal = WasmlineTypedInvocationCodec.encodeComponentResult(
                    WasmlineCallResult.Failure(
                        WasmlineFailure(
                            code = WasmlineErrorCode.HANDLER_FAILED,
                            message = "Typed Component host result could not be encoded.",
                        ),
                    ),
                )
            ) {
                is WasmlineCallResult.Success -> minimal.value
                is WasmlineCallResult.Failure -> ByteArray(0)
            }
        }
}
