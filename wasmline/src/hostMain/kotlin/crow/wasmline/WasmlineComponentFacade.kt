package crow.wasmline

import crow.wasmline.internal.component.WasmlineComponentHostDispatcher
import crow.wasmline.internal.component.WasmlineComponentInstanceConfiguration
import crow.wasmline.internal.component.WasmlineComponentModuleState
import crow.wasmline.internal.component.WasmlineComponentResourceDropResult
import crow.wasmline.internal.component.componentFailure
import crow.wasmline.internal.component.requireIdentifier
import crow.wasmline.internal.runtime.WasmlineRuntimeLock
import crow.wasmline.invocation.WasmlineCallResult
import crow.wasmline.invocation.WasmlineErrorCode
import crow.wasmline.invocation.WasmlineException

/**
 * Identifies the exact WIT package and world consumed by a generated Host binding.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
data class WasmlineComponentContract(val packageId: String, val world: String, val witSha256: String) {
    init {
        requireIdentifier(packageId, "WIT package id")
        requireIdentifier(world, "WIT world")
        require(SHA_256.matches(witSha256)) { "WIT SHA-256 must contain 64 lowercase hexadecimal characters." }
    }

    internal fun requireMatches(descriptor: WasmlineArtifactDescriptor) {
        val metadata = descriptor.contractMetadata
        requireMetadata(metadata, WasmlineTypedComponentContract.METADATA_WIT_PACKAGE, packageId)
        requireMetadata(metadata, WasmlineTypedComponentContract.METADATA_WORLD, world)
        requireMetadata(metadata, WasmlineTypedComponentContract.METADATA_WIT_SHA256, witSha256)
    }

    private fun requireMetadata(metadata: Map<String, String>, key: String, expected: String) {
        val actual = metadata[key]
        check(actual != null) { "Typed Component artifact is missing required contract metadata '$key'." }
        check(actual == expected) {
            "Typed Component contract mismatch for '$key': expected '$expected', actual '$actual'."
        }
    }

    private companion object {
        val SHA_256 = Regex("[0-9a-f]{64}")
    }
}

/**
 * Identifies one exported Component function by its canonical interface-qualified name.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
class WasmlineComponentExport private constructor(val interfaceId: WasmlineComponentInterfaceId?, val functionName: String) {
    val value: String = interfaceId?.let { "${it.value}#$functionName" } ?: functionName

    override fun equals(other: Any?): Boolean = other is WasmlineComponentExport && value == other.value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    companion object {
        fun of(interfaceId: WasmlineComponentInterfaceId, functionName: String): WasmlineComponentExport = WasmlineComponentExport(
            interfaceId = interfaceId,
            functionName = requireIdentifier(functionName, "Component export function"),
        )

        fun of(interfaceId: String, functionName: String): WasmlineComponentExport =
            of(WasmlineComponentInterfaceId.of(interfaceId), functionName)

        /** Creates a token for a function exported directly by the world rather than through an interface. */
        fun root(functionName: String): WasmlineComponentExport = WasmlineComponentExport(
            interfaceId = null,
            functionName = requireIdentifier(functionName, "Component root export function"),
        )
    }
}

/**
 * Describes one function emitted by a generated Component Host facade.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
data class WasmlineComponentFunctionBinding(val export: WasmlineComponentExport, val parameterCount: Int, val hasResult: Boolean) {
    init {
        require(parameterCount >= 0) { "Component parameter count must not be negative." }
    }
}

/**
 * Defines the generated binding for one WIT export interface.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
interface WasmlineComponentExportBinding<out Client> {
    val contract: WasmlineComponentContract
    val interfaceId: WasmlineComponentInterfaceId
    val functions: List<WasmlineComponentFunctionBinding>
    fun attach(instance: WasmlineComponentInstance): Client
}

/**
 * Defines the generated binding factory for one WIT import interface.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
interface WasmlineComponentImportBindingFactory<in Implementation : Any> {
    val contract: WasmlineComponentContract
    val interfaceId: WasmlineComponentInterfaceId
    val functions: List<WasmlineComponentFunctionId>
    fun bind(implementation: Implementation, registry: WasmlineComponentHostRegistry.Builder)
}

/**
 * Represents a WIT `option<T>` value without collapsing nesting levels.
 *
 * A Kotlin nullable type cannot distinguish `none` from `some(none)` when `T`
 * is itself an option, so generated bindings use this wrapper instead.
 *
 * Date: 2026-11-16
 * Author: crowforkotlin
 */
class WasmlineWitOption<out T>(val value: T?) {
    /** Returns whether this value carries a payload. */
    val isSome: Boolean get() = value != null

    companion object {
        /** The WIT `none` value. */
        fun <T> none(): WasmlineWitOption<T> = WasmlineWitOption(null)

        /** Wraps [value] as a WIT `some` value. */
        fun <T> some(value: T): WasmlineWitOption<T> = WasmlineWitOption(value)
    }
}

/**
 * Preserves the distinction between a WIT business result and a Wasmline runtime failure.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
sealed interface WasmlineWitResult<out Success, out Error> {
    /**
     * Represents a successful WIT result.
     *
     * Date: 2026-09-02
     * Author: crowforkotlin
     */
    data class Ok<Success>(val value: Success) : WasmlineWitResult<Success, Nothing>

    /**
     * Represents an error WIT result.
     *
     * Date: 2026-09-02
     * Author: crowforkotlin
     */
    data class Err<Error>(val error: Error) : WasmlineWitResult<Nothing, Error>
}

/**
 * Provides typed Component access over one loaded compiled artifact.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
class WasmlineComponentModule internal constructor(private val state: WasmlineComponentModuleState) {
    val descriptor: WasmlineArtifactDescriptor
        get() = state.descriptor

    fun instantiate(configure: WasmlineComponentInstanceBuilder.() -> Unit = {}): WasmlineComponentInstance {
        val builder = WasmlineComponentInstanceBuilder(descriptor).apply(configure)
        return state.instantiate(builder.build())
    }
}

/**
 * Builds the immutable import registry used by one Component instance.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
class WasmlineComponentInstanceBuilder internal constructor(private val descriptor: WasmlineArtifactDescriptor) {
    private val registry = WasmlineComponentHostRegistry.builder()
    private var requiredContract: WasmlineComponentContract? = null

    fun requireContract(contract: WasmlineComponentContract) {
        requiredContract?.let { check(it == contract) { "A Component instance cannot require two different WIT worlds." } }
        contract.requireMatches(descriptor)
        requiredContract = contract
    }

    fun bindImports(hostRegistry: WasmlineComponentHostRegistry) {
        registry.registerAll(hostRegistry)
    }

    fun <Implementation : Any> bind(binding: WasmlineComponentImportBindingFactory<Implementation>, implementation: Implementation) {
        requireContract(binding.contract)
        binding.bind(implementation, registry)
    }

    internal fun build(): WasmlineComponentInstanceConfiguration = WasmlineComponentInstanceConfiguration(
        contract = requiredContract,
        registry = registry.build(),
    )
}

/**
 * Represents one isolated Store, Linker, and Component instance with immutable imports.
 *
 * Concurrent use of one instance or its resource wrappers is unsupported. The
 * instance lock serializes host-side mutations, not generated argument
 * preparation or wrapper ownership transfers; callers must serialize the whole
 * operation. Guest calls are synchronous and cannot be interrupted by closing
 * the instance or cancelling a host coroutine.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
class WasmlineComponentInstance internal constructor(
    private val state: WasmlineComponentModuleState,
    internal val instanceKey: String,
    private val contract: WasmlineComponentContract?,
    private val dispatcher: WasmlineComponentHostDispatcher,
) {
    private val lock = WasmlineRuntimeLock()
    private var closed = false
    private var released = false
    private var activeInvocations = 0

    val descriptor: WasmlineArtifactDescriptor
        get() = state.descriptor

    fun invoke(
        export: WasmlineComponentExport,
        arguments: List<WasmlineComponentValue> = emptyList(),
    ): WasmlineCallResult<WasmlineComponentCallResult> {
        var shouldReleaseAfterInvoke = false
        return try {
            lock.withLock {
                if (closed) {
                    return@withLock componentFailure(
                        WasmlineErrorCode.SESSION_CLOSED,
                        "Component instance is closed.",
                    )
                }
                activeInvocations += 1
                try {
                    state.invoke(instanceKey, export.value, arguments)
                } finally {
                    activeInvocations -= 1
                    if (closed && activeInvocations == 0 && !released) {
                        released = true
                        shouldReleaseAfterInvoke = true
                    }
                }
            }
        } finally {
            if (shouldReleaseAfterInvoke) {
                releaseNow()
            }
        }
    }

    fun <Client> link(binding: WasmlineComponentExportBinding<Client>): Client = lock.withLock {
        check(!closed) { "Cannot link a generated binding after the Component instance was closed." }
        binding.contract.requireMatches(descriptor)
        contract?.let {
            check(it == binding.contract) { "Generated binding contract does not match the instantiated Component contract." }
        }
        check(binding.functions.isNotEmpty()) { "Generated Component export binding declares no functions." }
        binding.attach(this)
    }

    internal fun dropResource(reference: WasmlineComponentValue.ResourceValue): WasmlineComponentResourceDropResult = lock.withLock {
        check(!closed) { "Cannot drop a Component resource after the instance was closed." }
        check(reference.instanceKey == instanceKey) { "Component resource belongs to a different instance." }
        check(reference.ownership == WasmlineComponentResourceOwnership.OWN) {
            "Borrowed Component resources are scoped to their invocation and cannot be closed explicitly."
        }
        state.dropResource(instanceKey, reference)
    }

    internal fun requireResourceAccess(reference: WasmlineComponentValue.ResourceValue) = lock.withLock {
        check(!closed) { "Cannot access a Component resource after the instance was closed." }
        check(reference.instanceKey == instanceKey) { "Component resource belongs to a different instance." }
    }

    fun createHostResource(resourceId: WasmlineComponentResourceId, implementation: Any): WasmlineComponentValue.ResourceValue =
        lock.withLock {
            check(!closed) { "Cannot create a Host resource after the Component instance was closed." }
            val representation = dispatcher.createResource(resourceId, implementation)
            when (
                val created = state.createHostResource(instanceKey, resourceId, representation)
            ) {
                is WasmlineCallResult.Success -> created.value.also {
                    dispatcher.bindResourceReference(representation, it)
                }

                is WasmlineCallResult.Failure -> {
                    dispatcher.discardResource(representation)
                    throw WasmlineException(created.failure)
                }
            }
        }

    /** Snapshot of Host-defined resources retained by this instance. */
    fun resourceDiagnostics(): WasmlineComponentResourceDiagnostics =
        WasmlineComponentResourceDiagnostics(activeHostResources = dispatcher.activeResourceCount())

    fun close() {
        val shouldRelease = lock.withLock {
            closed = true
            if (activeInvocations == 0 && !released) {
                released = true
                true
            } else {
                false
            }
        }
        if (shouldRelease) {
            releaseNow()
        }
    }

    private fun releaseNow() {
        try {
            state.release(instanceKey)
        } finally {
            dispatcher.releaseResources()
        }
    }
}

/**
 * Reports the Host resource count for one live Component instance.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
data class WasmlineComponentResourceDiagnostics(val activeHostResources: Int)

/**
 * Host-side lifetime wrapper for a Component `own<T>` value.
 *
 * The wrapper carries no ABI logic: its reference is validated and dropped by
 * the owning Wasmline Component instance. A borrowed value must be represented
 * by a call-scoped adapter and must not be wrapped as this type.
 *
 * [close] distinguishes a rejected request from a failed drop. A rejection
 * before the native reference is consumed throws [IllegalStateException] and
 * leaves the wrapper open, so the carrier stays usable. Once the drop consumed
 * the reference, the wrapper reaches its terminal closed state even when
 * resource destruction or a Host drop callback fails; that failure then
 * surfaces as [WasmlineException] carrying the original code and message, and a
 * later [close] is a no-op.
 *
 * [transferToComponent] consumes the wrapper immediately, before generated
 * argument preparation finishes or the native invocation begins. Ownership is
 * not restored if later argument preparation, validation, or guest execution
 * fails. Do not reuse the wrapper after transfer. Concurrent access to one
 * wrapper or its owning instance is unsupported; callers must serialize the
 * complete operation, including argument preparation and transfer.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
abstract class WasmlineComponentResource protected constructor(
    protected val instance: WasmlineComponentInstance,
    reference: WasmlineComponentValue.ResourceValue,
) : AutoCloseable {
    private var currentReference: WasmlineComponentValue.ResourceValue? = reference

    val isClosed: Boolean
        get() = currentReference == null

    protected val reference: WasmlineComponentValue.ResourceValue
        get() = currentReference
            ?.also(instance::requireResourceAccess)
            ?: error("Component resource is already closed.")

    final override fun close() {
        val value = currentReference ?: return
        check(value.ownership == WasmlineComponentResourceOwnership.OWN) {
            "Borrowed Component resources cannot be closed explicitly."
        }
        when (val outcome = instance.dropResource(value)) {
            is WasmlineComponentResourceDropResult.Rejected -> throw IllegalStateException(
                "Component resource drop failed or the resource is stale: ${outcome.failure.message}",
            )

            is WasmlineComponentResourceDropResult.Dropped -> currentReference = null

            is WasmlineComponentResourceDropResult.ConsumedCleanupFailed -> {
                currentReference = null
                throw WasmlineException(outcome.failure)
            }
        }
    }

    /** Returns the opaque carrier accepted by generated WIT codecs. */
    fun toComponentValue(): WasmlineComponentValue.ResourceValue = reference

    /**
     * Consumes this `own<T>` wrapper immediately and returns its Component carrier.
     *
     * Generated bindings call this during argument preparation, before invoking
     * the Component. A later preparation, validation, or invocation failure does
     * not restore the wrapper's ownership.
     */
    fun transferToComponent(): WasmlineComponentValue.ResourceValue {
        val value = reference
        check(value.ownership == WasmlineComponentResourceOwnership.OWN) {
            "Only owned Component resources can transfer ownership."
        }
        currentReference = null
        return value
    }
}

/**
 * Provides the base class for generated wrappers around a guest-exported resource.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
abstract class WasmlineGuestComponentResource protected constructor(
    instance: WasmlineComponentInstance,
    reference: WasmlineComponentValue.ResourceValue,
) : WasmlineComponentResource(instance, reference)

/**
 * Provides the base class for generated wrappers around a Host-defined imported resource.
 *
 * Date: 2026-09-02
 * Author: crowforkotlin
 */
abstract class WasmlineHostComponentResource protected constructor(
    instance: WasmlineComponentInstance,
    reference: WasmlineComponentValue.ResourceValue,
) : WasmlineComponentResource(instance, reference)

inline fun <Result> WasmlineComponentInstance.use(block: (WasmlineComponentInstance) -> Result): Result = try {
    block(this)
} finally {
    close()
}

/** Requests the typed WIT capability from the unified loaded artifact handle. */
fun Wasmline.component(): WasmlineComponentModule {
    require(descriptor.executionModel == WasmlineExecutionModel.COMPONENT_MODEL) {
        "Typed Component capability requires executionModel=COMPONENT_MODEL."
    }
    require(descriptor.invocationProtocol == WasmlineInvocationProtocol.COMPONENT_EXPORT) {
        "Typed Component capability requires invocationProtocol=COMPONENT_EXPORT, actual ${descriptor.invocationProtocol}."
    }
    return componentModuleState.module
}
