@file:OptIn(ExperimentalForeignApi::class)
@file:Suppress("unused")

package crow.wasmline

import crow.wasmline.internal.bridge.WasmlineHostDispatcher
import crow.wasmline.internal.component.WasmlineComponentBindings
import crow.wasmline.internal.component.WasmlineComponentHostDispatcher
import crow.wasmline.internal.component.WasmlineComponentModuleState
import crow.wasmline.internal.component.WasmlineComponentResourceDropResult
import crow.wasmline.internal.component.decodeComponentResourceDropCarrier
import crow.wasmline.internal.core.CoreWasmBackendModule
import crow.wasmline.internal.invocation.WasmlineTypedInvocationCodec
import crow.wasmline.internal.protocol.WasmlineResponseCodec
import crow.wasmline.internal.runtime.WasmlineHandleState
import crow.wasmline.internal.runtime.WasmlineRuntimeLock
import crow.wasmline.internal.runtime.decodeArtifactLoadResult
import crow.wasmline.internal.service.WasmlineHostServiceRegistry
import crow.wasmline.invocation.WasmlineCallResult
import crow.wasmline.invocation.WasmlineErrorCode
import crow.wasmline.invocation.WasmlineFailure
import crow.wasmline.native.c.*
import kotlinx.cinterop.*
import crow.wasmline.extensions.ensureNativeRuntimeLoaded as ensureLinkedNativeRuntimeLoaded

/**
 * Kotlin/Native host handle backed by the portable Wasmline C ABI.
 *
 * Author: crowforkotlin
 * Date: 2026-08-19
 */
actual class Wasmline internal actual constructor(
    private val moduleKey: String,
    actual val config: WasmlineConfig,
    actual val descriptor: WasmlineArtifactDescriptor,
) {
    private val lifecycle = WasmlineHandleState(this)

    internal actual val hostServiceRegistry: WasmlineHostServiceRegistry = WasmlineHostServiceRegistry()
    internal actual val componentModuleState: WasmlineComponentModuleState = WasmlineComponentModuleState(this)

    actual fun bindComponentHost(registry: WasmlineComponentHostRegistry): Wasmline = WasmlineComponentBindings.bindHost(this, registry)

    actual fun bindComponentService(handler: (action: String, payload: ByteArray) -> WasmlineCallResult<ByteArray>): Wasmline =
        WasmlineComponentBindings.bindService(this, handler)

    internal actual fun setOutbound(dispatcher: WasmlineHostDispatcher) {
        check(!lifecycle.isClosed) { "Wasmline handle is closed." }
        val previous = WasmlineCallbackRegistry.register(moduleKey, dispatcher)
        if (!wasmline_try_set_outbound_handler(
                moduleKey,
                config.serialization.factoryId,
                staticCFunction(::nativeStaticOutboundCallback),
            )
        ) {
            WasmlineCallbackRegistry.restore(moduleKey, dispatcher, previous)
            throw IllegalStateException("Failed to install the outbound host dispatcher for '$moduleKey'.")
        }
    }

    internal actual fun setComponentHostDispatcher(dispatcher: WasmlineComponentHostDispatcher) {
        check(!lifecycle.isClosed) { "Wasmline handle is closed." }
        val previous = WasmlineComponentHostCallbackRegistry.register(moduleKey, dispatcher)
        if (!wasmline_set_component_host_handler(moduleKey, staticCFunction(::nativeStaticComponentHostCallback))) {
            WasmlineComponentHostCallbackRegistry.restore(moduleKey, dispatcher, previous)
            throw IllegalStateException("Failed to install the typed Component host dispatcher for '$moduleKey'.")
        }
    }

    internal actual fun call(action: String, inputBytes: ByteArray): ByteArray = memScoped {
        val keyCstr = moduleKey
        val actionCstr = action
        val dataSize = inputBytes.size.toULong()

        val outLen = alloc<ULongVar>()

        inputBytes.usePinned { pinned ->
            val dataPtr = if (inputBytes.isNotEmpty()) pinned.addressOf(0) else null
            val resultPtr = wasmline_invoke_inbound(
                keyCstr,
                actionCstr,
                action.utf8ByteLength(),
                dataPtr,
                dataSize,
                outLen.ptr,
            )

            if (resultPtr == null) {
                return@memScoped byteArrayOf()
            }

            try {
                if (outLen.value > Int.MAX_VALUE.toULong()) {
                    return@memScoped byteArrayOf()
                }
                val length = outLen.value.toInt()
                if (length == 0) {
                    return@memScoped byteArrayOf()
                }

                resultPtr.readBytes(length)
            } finally {
                wasmline_free_memory(resultPtr)
            }
        }
    }

    internal actual fun invokeRawCarrier(exportName: String, arguments: ByteArray): WasmlineCallResult<ByteArray> =
        invokeTypedCarrier(arguments) { dataPtr, dataSize, outLen ->
            wasmline_invoke_raw(moduleKey, exportName, exportName.utf8ByteLength(), dataPtr, dataSize, outLen)
        }

    internal actual fun createCoreWasmBackend(): WasmlineCallResult<CoreWasmBackendModule> =
        createNativeCoreWasmBackend(moduleKey, descriptor)

    actual fun asCoreWasmModule(): WasmlineCallResult<CoreWasmModule> = lifecycle.coreModule()

    internal actual fun invokeComponentCarrier(exportName: String, arguments: ByteArray): WasmlineCallResult<ByteArray> =
        invokeTypedCarrier(arguments) { dataPtr, dataSize, outLen ->
            wasmline_invoke_component(moduleKey, exportName, exportName.utf8ByteLength(), dataPtr, dataSize, outLen)
        }

    internal actual fun instantiateComponentInstance(instanceKey: String, dispatcher: WasmlineComponentHostDispatcher): Boolean {
        WasmlineComponentHostCallbackRegistry.register(instanceKey, dispatcher)
        if (wasmline_instantiate_component(moduleKey, instanceKey, staticCFunction(::nativeStaticComponentHostCallback))) return true
        WasmlineComponentHostCallbackRegistry.unregister(instanceKey)
        return false
    }

    internal actual fun invokeComponentInstanceCarrier(
        instanceKey: String,
        exportName: String,
        arguments: ByteArray,
    ): WasmlineCallResult<ByteArray> = invokeTypedCarrier(arguments) { dataPtr, dataSize, outLen ->
        wasmline_invoke_component_instance(
            instanceKey,
            exportName,
            exportName.utf8ByteLength(),
            dataPtr,
            dataSize,
            outLen,
        )
    }

    internal actual fun releaseComponentInstance(instanceKey: String) {
        WasmlineComponentHostCallbackRegistry.unregister(instanceKey)
        wasmline_release_component_instance(instanceKey)
    }

    internal actual fun dropComponentResource(
        instanceKey: String,
        reference: WasmlineComponentValue.ResourceValue,
    ): WasmlineComponentResourceDropResult {
        val encoded = when (val carrier = WasmlineTypedInvocationCodec.encodeComponentArguments(listOf(reference))) {
            is WasmlineCallResult.Failure -> return WasmlineComponentResourceDropResult.Rejected(carrier.failure)
            is WasmlineCallResult.Success -> carrier.value
        }
        return memScoped {
            val outLen = alloc<ULongVar>()
            val pointer = encoded.usePinned { pinned ->
                wasmline_drop_component_resource_outcome(
                    instanceKey,
                    if (encoded.isEmpty()) null else pinned.addressOf(0),
                    encoded.size.toULong(),
                    outLen.ptr,
                )
            } ?: return@memScoped WasmlineComponentResourceDropResult.Rejected(
                WasmlineFailure(WasmlineErrorCode.TRANSPORT_FAILURE, "Native Component resource drop returned no response."),
            )
            val carrier = try {
                if (outLen.value > Int.MAX_VALUE.toULong()) {
                    return@memScoped WasmlineComponentResourceDropResult.Rejected(
                        WasmlineFailure(WasmlineErrorCode.TRANSPORT_FAILURE, "Native Component resource drop carrier is too large."),
                    )
                }
                pointer.readBytes(outLen.value.toInt())
            } finally {
                wasmline_free_memory(pointer)
            }
            decodeComponentResourceDropCarrier(carrier)
        }
    }

    internal actual fun createComponentHostResource(
        instanceKey: String,
        interfaceId: String,
        resourceName: String,
        representation: UInt,
    ): WasmlineCallResult<WasmlineComponentValue.ResourceValue> = memScoped {
        val outLen = alloc<ULongVar>()
        val pointer = wasmline_create_component_host_resource(instanceKey, interfaceId, resourceName, representation, outLen.ptr)
            ?: return@memScoped WasmlineCallResult.Failure(
                WasmlineFailure(WasmlineErrorCode.COMPONENT_RESOURCE_INVALID, "Native Host resource creation failed."),
            )
        val encoded = try {
            if (outLen.value > Int.MAX_VALUE.toULong()) {
                return@memScoped WasmlineCallResult.Failure(
                    WasmlineFailure(WasmlineErrorCode.COMPONENT_RESOURCE_INVALID, "Native Host resource carrier is too large."),
                )
            }
            pointer.readBytes(outLen.value.toInt())
        } finally {
            wasmline_free_memory(pointer)
        }
        when (val decoded = WasmlineTypedInvocationCodec.decodeComponentArguments(encoded)) {
            is WasmlineCallResult.Failure -> decoded

            is WasmlineCallResult.Success -> {
                val resource = decoded.value.singleOrNull() as? WasmlineComponentValue.ResourceValue
                if (resource != null) {
                    WasmlineCallResult.Success(resource)
                } else {
                    WasmlineCallResult.Failure(
                        WasmlineFailure(WasmlineErrorCode.COMPONENT_RESOURCE_INVALID, "Native Host resource carrier is invalid."),
                    )
                }
            }
        }
    }

    actual fun close() {
        if (!lifecycle.beginClose()) return
        lifecycle.closeCoreModule()
        componentModuleState.close()
        hostServiceRegistry.clear()
        WasmlineCallbackRegistry.unregister(moduleKey)
        WasmlineComponentHostCallbackRegistry.unregister(moduleKey)
        wasmline_release_module(moduleKey)
    }
}

private fun invokeTypedCarrier(
    inputBytes: ByteArray,
    invoke: (CPointer<ByteVar>?, ULong, CPointer<ULongVar>) -> CPointer<ByteVar>?,
): WasmlineCallResult<ByteArray> = memScoped {
    val outLen = alloc<ULongVar>()
    val resultPtr = inputBytes.usePinned { pinned ->
        val dataPtr = if (inputBytes.isEmpty()) null else pinned.addressOf(0)
        invoke(dataPtr, inputBytes.size.toULong(), outLen.ptr)
    }
    if (resultPtr == null) {
        return@memScoped WasmlineCallResult.Failure(
            WasmlineFailure(WasmlineErrorCode.TRANSPORT_FAILURE, "Native typed invocation returned no response."),
        )
    }
    val result = try {
        if (outLen.value > Int.MAX_VALUE.toULong()) {
            return@memScoped WasmlineCallResult.Failure(
                WasmlineFailure(WasmlineErrorCode.TRANSPORT_FAILURE, "Native typed invocation response is too large."),
            )
        }
        resultPtr.readBytes(outLen.value.toInt())
    } finally {
        wasmline_free_memory(resultPtr)
    }
    WasmlineCallResult.Success(result)
}

internal fun ensureNativeRuntimeLoaded() {
    ensureLinkedNativeRuntimeLoaded()
    wasmline_native_engine_link_anchor()
    nativeRuntimeCapabilities
}

internal actual fun platformWasmlinePreload() {
    ensureNativeRuntimeLoaded()
}

internal actual fun platformWasmlineShutdown() {
    ensureNativeRuntimeLoaded()
    wasmline_release_engine()
    WasmlineCallbackRegistry.clear()
    WasmlineComponentHostCallbackRegistry.clear()
    NativeRawImportRegistry.clear()
}

internal actual fun platformWasmlineWarmUp(engine: WasmlineEngineKind) {
    ensureNativeRuntimeLoaded()
    val usePulley = engine == WasmlineEngineKind.PULLEY
    val supported = engine in requireNotNull(nativeRuntimeCapabilities.nativeRuntimeInfo).supportedEngines
    require(supported) {
        "The linked Wasmline runtime does not support the $engine engine."
    }
    check(wasmline_warmup_engine(usePulley)) {
        "Cannot select the $engine engine while artifacts for another engine are still loaded."
    }
}

internal actual fun platformWasmlineRuntimeCapabilities(): WasmlineRuntimeCapabilities {
    ensureNativeRuntimeLoaded()
    return nativeRuntimeCapabilities
}

internal actual fun platformWasmlineNativeRuntimeInfo(): WasmlineNativeRuntimeInfo? =
    platformWasmlineRuntimeCapabilities().nativeRuntimeInfo

private val nativeRuntimeCapabilities: WasmlineRuntimeCapabilities by lazy {
    val identity = requireNotNull(wasmline_get_native_runtime_identity()?.pointed) {
        "Native Wasmline runtime identity is unavailable."
    }
    val formatCapabilities = identity.supported_artifact_formats
    WasmlineRuntimeCapabilities(
        backend = when (identity.backend) {
            2 -> WasmlineEngineKind.CRANELIFT
            1 -> WasmlineEngineKind.PULLEY
            else -> error("Native Wasmline runtime reported an unknown backend.")
        },
        supportedArtifactFormats = buildSet {
            if (formatCapabilities and 1u != 0u) add(WasmlineArtifactFormat.CWASM)
            if (formatCapabilities and 2u != 0u) add(WasmlineArtifactFormat.PWASM)
        },
        wasmtimeVersion = requireNotNull(identity.wasmtime_version).toKString(),
        aotCompatibilityProfileIdsByBackend = buildMap {
            identity.cranelift_aot_compatibility_profile_id?.toKString()?.takeIf(String::isNotBlank)?.let {
                put(WasmlineEngineKind.CRANELIFT, setOf(it))
            }
            identity.pulley_aot_compatibility_profile_id?.toKString()?.takeIf(String::isNotBlank)?.let {
                put(WasmlineEngineKind.PULLEY, setOf(it))
            }
        },
        nativeBridgeAbiVersion = identity.native_bridge_abi_version,
        wasmlineReleaseVersion = requireNotNull(identity.wasmline_release_version).toKString(),
        operatingSystem = requireNotNull(identity.operating_system).toKString(),
        architecture = requireNotNull(identity.architecture).toKString(),
        pointerWidth = identity.pointer_width,
        supportedCpuFeatureProfiles = requireNotNull(identity.supported_cpu_feature_profiles)
            .toKString()
            .split(',')
            .filter(String::isNotBlank)
            .toSet(),
    ).validatedNativeIdentity()
}

internal actual fun platformWasmlineLoadArtifact(filepath: String, config: WasmlineConfig): WasmlineLoadState =
    platformWasmlineLoadArtifact(WasmlineArtifactDescriptor(path = filepath), config)

internal actual fun platformWasmlineLoadArtifact(descriptor: WasmlineArtifactDescriptor, config: WasmlineConfig): WasmlineLoadState {
    val isUnsafe = !config.supportConcurrent
    return WasmlineLocalArtifactBridge.load(
        descriptor = descriptor,
        config = config,
        platform = object : WasmlinePlatformArtifactBridge {
            override fun createWasmline(moduleKey: String, config: WasmlineConfig, descriptor: WasmlineArtifactDescriptor): Wasmline =
                Wasmline(moduleKey, config, descriptor)

            override fun resolveArtifact(path: String): ResolvedPrecompiledArtifact? {
                if (!wasmline_path_exists(path)) return null
                return ResolvedPrecompiledArtifact(
                    artifactPath = path,
                )
            }

            override fun validationError(descriptor: WasmlineArtifactDescriptor): String? =
                descriptor.runtimeCompatibilityError(platformWasmlineRuntimeCapabilities())

            override fun requiresExplicitArtifactFormat(): Boolean = true

            override fun loadPrecompiled(
                moduleKey: String,
                path: String,
                descriptor: WasmlineArtifactDescriptor,
            ): WasmlineCallResult<Unit> {
                ensureNativeRuntimeLoaded()
                val formatCode = descriptor.artifactFormat?.nativeBridgeCode() ?: return WasmlineCallResult.Failure(
                    WasmlineFailure(
                        WasmlineErrorCode.ARTIFACT_DESCRIPTOR_INVALID,
                        "Native artifact loading requires an explicit artifactFormat.",
                    ),
                )
                val response = when (descriptor.executionModel) {
                    WasmlineExecutionModel.CORE_WASM -> memScoped {
                        val outLen = alloc<ULongVar>()
                        val pointer = wasmline_load_module_with_format(moduleKey, path, formatCode, isUnsafe, outLen.ptr)
                        readArtifactLoadResponse(pointer, outLen.value)
                    }

                    WasmlineExecutionModel.COMPONENT_MODEL -> memScoped {
                        val outLen = alloc<ULongVar>()
                        val pointer = wasmline_load_component_with_format(moduleKey, path, formatCode, isUnsafe, outLen.ptr)
                        readArtifactLoadResponse(pointer, outLen.value)
                    }
                }
                return decodeArtifactLoadResult(response)
            }
        },
    )
}

private fun readArtifactLoadResponse(pointer: CPointer<ByteVar>?, length: ULong): ByteArray? {
    if (pointer == null || length > Int.MAX_VALUE.toULong()) {
        if (pointer != null) wasmline_free_memory(pointer)
        return null
    }
    return try {
        pointer.readBytes(length.toInt())
    } finally {
        wasmline_free_memory(pointer)
    }
}

private object WasmlineCallbackRegistry {
    private val dispatchers = mutableMapOf<String, WasmlineHostDispatcher>()
    private val lock = WasmlineRuntimeLock()

    fun register(key: String, dispatcher: WasmlineHostDispatcher): WasmlineHostDispatcher? =
        lock.withLock { dispatchers.put(key, dispatcher) }

    fun restore(key: String, rejected: WasmlineHostDispatcher, previous: WasmlineHostDispatcher?) {
        lock.withLock {
            if (dispatchers[key] === rejected) {
                if (previous == null) dispatchers.remove(key) else dispatchers[key] = previous
            }
        }
    }

    fun unregister(key: String) {
        lock.withLock {
            dispatchers.remove(key)
        }
    }

    fun find(key: String): WasmlineHostDispatcher? = lock.withLock { dispatchers[key] }

    fun clear() {
        lock.withLock { dispatchers.clear() }
    }
}

/**
 * Stores typed Component host dispatchers for Native artifact and instance keys.
 *
 * Author: crowforkotlin
 * Date: 2026-08-19
 */
internal object WasmlineComponentHostCallbackRegistry {
    private val dispatchers = mutableMapOf<String, WasmlineComponentHostDispatcher>()
    private val lock = WasmlineRuntimeLock()

    fun register(key: String, dispatcher: WasmlineComponentHostDispatcher): WasmlineComponentHostDispatcher? =
        lock.withLock { dispatchers.put(key, dispatcher) }

    fun restore(key: String, rejected: WasmlineComponentHostDispatcher, previous: WasmlineComponentHostDispatcher?) {
        lock.withLock {
            if (dispatchers[key] === rejected) {
                if (previous == null) dispatchers.remove(key) else dispatchers[key] = previous
            }
        }
    }

    fun unregister(key: String) {
        lock.withLock {
            dispatchers.remove(key)
        }
    }

    fun find(key: String): WasmlineComponentHostDispatcher? = lock.withLock { dispatchers[key] }

    fun clear() {
        lock.withLock { dispatchers.clear() }
    }
}

private fun callbackLength(value: ULong): Int? = if (value > Int.MAX_VALUE.toULong()) null else value.toInt()

/** Dispatches an outbound Native callback without allowing exceptions across C. */
internal fun nativeStaticOutboundCallback(
    key: CPointer<ByteVar>?,
    keyLen: ULong,
    action: CPointer<ByteVar>?,
    actionLen: ULong,
    payload: CPointer<ByteVar>?,
    payloadLen: ULong,
    outLen: CPointer<ULongVar>?,
): CPointer<ByteVar>? {
    outLen?.pointed?.value = 0uL
    return try {
        val keySize = callbackLength(keyLen)
        val actionSize = callbackLength(actionLen)
        val payloadSize = callbackLength(payloadLen)
        val response = if (keySize == null || actionSize == null || payloadSize == null) {
            WasmlineResponseCodec.encodeFailure(
                WasmlineFailure(
                    code = WasmlineErrorCode.TRANSPORT_FAILURE,
                    message = "Native outbound callback received an oversized buffer.",
                ),
            )
        } else if ((keySize > 0 && key == null) || (actionSize > 0 && action == null) || (payloadSize > 0 && payload == null)) {
            WasmlineResponseCodec.encodeFailure(
                WasmlineFailure(
                    code = WasmlineErrorCode.TRANSPORT_FAILURE,
                    message = "Native outbound callback received a null buffer.",
                ),
            )
        } else {
            val keyStr = key?.readBytes(keySize)?.decodeToString() ?: ""
            val actionStr = action?.readBytes(actionSize)?.decodeToString() ?: ""
            val payloadBytes = payload?.readBytes(payloadSize) ?: byteArrayOf()
            val dispatcher = WasmlineCallbackRegistry.find(keyStr)
            try {
                if (dispatcher == null) {
                    WasmlineResponseCodec.encodeFailure(
                        WasmlineFailure(
                            code = WasmlineErrorCode.ACTION_NOT_BOUND,
                            message = "No Wasmline outbound action is bound.",
                        ),
                    )
                } else {
                    dispatcher.dispatch(actionStr, payloadBytes)
                }
            } catch (error: Throwable) {
                WasmlineResponseCodec.encodeFailure(
                    WasmlineFailure(
                        code = WasmlineErrorCode.HANDLER_FAILED,
                        message = error.message ?: "Wasmline outbound action handler failed.",
                    ),
                )
            }
        }

        if (response.isEmpty()) return null

        val result = wasmline_allocate_memory(response.size.toULong()) ?: return null
        response.forEachIndexed { index, value -> result[index] = value }
        outLen?.pointed?.value = response.size.toULong()
        result
    } catch (_: Throwable) {
        outLen?.pointed?.value = 0uL
        null
    }
}

private fun encodeComponentHostFailure(code: WasmlineErrorCode, message: String): ByteArray = when (
    val encoded = WasmlineTypedInvocationCodec.encodeComponentResult(
        WasmlineCallResult.Failure(WasmlineFailure(code, message)),
    )
) {
    is WasmlineCallResult.Success -> encoded.value
    is WasmlineCallResult.Failure -> byteArrayOf()
}

/** Dispatches a typed Component host import without allowing exceptions across C. */
internal fun nativeStaticComponentHostCallback(
    key: CPointer<ByteVar>?,
    keyLen: ULong,
    interfaceName: CPointer<ByteVar>?,
    interfaceNameLen: ULong,
    functionName: CPointer<ByteVar>?,
    functionNameLen: ULong,
    arguments: CPointer<ByteVar>?,
    argumentsLen: ULong,
    outLen: CPointer<ULongVar>?,
): CPointer<ByteVar>? {
    outLen?.pointed?.value = 0uL
    return try {
        val keySize = callbackLength(keyLen)
        val interfaceSize = callbackLength(interfaceNameLen)
        val functionSize = callbackLength(functionNameLen)
        val argumentsSize = callbackLength(argumentsLen)
        val response: ByteArray? = if (keySize == null || interfaceSize == null || functionSize == null || argumentsSize == null) {
            encodeComponentHostFailure(
                WasmlineErrorCode.TRANSPORT_FAILURE,
                "Native typed Component callback received an oversized buffer.",
            )
        } else if ((keySize > 0 && key == null) ||
            (interfaceSize > 0 && interfaceName == null) ||
            (functionSize > 0 && functionName == null) ||
            (argumentsSize > 0 && arguments == null)
        ) {
            encodeComponentHostFailure(
                WasmlineErrorCode.TRANSPORT_FAILURE,
                "Native typed Component callback received a null buffer.",
            )
        } else {
            val keyString = key?.readBytes(keySize)?.decodeToString() ?: ""
            val interfaceString = interfaceName?.readBytes(interfaceSize)?.decodeToString() ?: ""
            val functionString = functionName?.readBytes(functionSize)?.decodeToString() ?: ""
            val argumentBytes = arguments?.readBytes(argumentsSize) ?: byteArrayOf()
            val dispatcher = WasmlineComponentHostCallbackRegistry.find(keyString)
            try {
                if (dispatcher == null) {
                    encodeComponentHostFailure(
                        WasmlineErrorCode.ACTION_NOT_BOUND,
                        "No typed Component host adapter is bound.",
                    )
                } else {
                    dispatcher.dispatch(interfaceString, functionString, argumentBytes)
                }
            } catch (error: Throwable) {
                encodeComponentHostFailure(
                    WasmlineErrorCode.HANDLER_FAILED,
                    error.message ?: "Native typed Component host adapter failed.",
                )
            }
        }

        if (response == null || response.isEmpty()) return null

        val result = wasmline_allocate_memory(response.size.toULong()) ?: return null
        response.forEachIndexed { index, value -> result[index] = value }
        outLen?.pointed?.value = response.size.toULong()
        result
    } catch (_: Throwable) {
        outLen?.pointed?.value = 0uL
        null
    }
}
