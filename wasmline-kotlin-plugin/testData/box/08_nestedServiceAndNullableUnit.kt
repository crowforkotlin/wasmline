// WITH_STDLIB

@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package test.ir.nested

import crow.wasmline.WasmlineService
import crow.wasmline.internal.bridge.WasmlineEndpoint
import crow.wasmline.internal.bridge.WasmlineGeneratedBridge
import crow.wasmline.serialization.WasmlineProtobufSerializationFactory
import crow.wasmline.serialization.WasmlineSerializationFactory
import kotlinx.serialization.KSerializer

private object NullableUnitTestFactory : WasmlineSerializationFactory {
    override val id: String = "nullable-unit-test"

    override fun <T> encode(serializer: KSerializer<T>, value: T): ByteArray =
        if (serializer.descriptor.isNullable && serializer.descriptor.serialName == "kotlin.Unit?") {
            byteArrayOf(if (value == null) 0 else 1)
        } else {
            WasmlineProtobufSerializationFactory.encode(serializer, value)
        }

    @Suppress("UNCHECKED_CAST")
    override fun <T> decode(serializer: KSerializer<T>, payload: ByteArray): T =
        if (serializer.descriptor.isNullable && serializer.descriptor.serialName == "kotlin.Unit?") {
            (if (payload.single() == 0.toByte()) null else Unit) as T
        } else {
            WasmlineProtobufSerializationFactory.decode(serializer, payload)
        }
}

class OuterA {
    interface Api : WasmlineService {
        fun tag(): String
        fun maybeUnit(returnUnit: Boolean): Unit?
    }
}

class OuterB {
    interface Api : WasmlineService {
        fun tag(): String
    }
}

private class ImplA : OuterA.Api {
    override fun tag(): String = "A"
    override fun maybeUnit(returnUnit: Boolean): Unit? = if (returnUnit) Unit else null
}

private class ImplB : OuterB.Api {
    override fun tag(): String = "B"
}

fun box(): String {
    val actions = mutableMapOf<String, (ByteArray) -> ByteArray>()
    val endpoint = object : WasmlineEndpoint {
        override fun invoke(action: String, payload: ByteArray): ByteArray =
            requireNotNull(actions[action]) { "Unbound action: $action" }(payload)
    }

    val bridgeClassA = Class.forName("test.ir.nested.OuterA_Api_WasmlineBridge")
    val ctorA = bridgeClassA.getConstructor(
        WasmlineEndpoint::class.java,
        OuterA.Api::class.java,
        WasmlineSerializationFactory::class.java,
    )
    val binderA = ctorA.newInstance(endpoint, ImplA(), NullableUnitTestFactory) as WasmlineGeneratedBridge
    binderA.bind { action, handler -> actions[action] = handler }
    val proxyA = ctorA.newInstance(endpoint, null, NullableUnitTestFactory) as OuterA.Api

    val bridgeClassB = Class.forName("test.ir.nested.OuterB_Api_WasmlineBridge")
    val ctorB = bridgeClassB.getConstructor(
        WasmlineEndpoint::class.java,
        OuterB.Api::class.java,
        WasmlineSerializationFactory::class.java,
    )
    val binderB = ctorB.newInstance(endpoint, ImplB(), WasmlineProtobufSerializationFactory) as WasmlineGeneratedBridge
    binderB.bind { action, handler -> actions[action] = handler }
    val proxyB = ctorB.newInstance(endpoint, null, WasmlineProtobufSerializationFactory) as OuterB.Api

    if (proxyA.tag() != "A") return "OuterA.Api returned ${proxyA.tag()}"
    if (proxyB.tag() != "B") return "OuterB.Api returned ${proxyB.tag()}"
    if (proxyA.maybeUnit(false) != null) return "Expected null from maybeUnit(false)"
    if (proxyA.maybeUnit(true) != Unit) return "Expected Unit from maybeUnit(true)"
    return "OK"
}
