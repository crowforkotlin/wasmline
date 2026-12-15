package crow.wasmline.internal.core

import crow.wasmline.RawFunctionSignature
import crow.wasmline.RawImport
import crow.wasmline.RawValue
import crow.wasmline.RawValueType
import crow.wasmline.invocation.WasmlineCallResult
import crow.wasmline.invocation.WasmlineErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CoreWasmNativeCodecTest {
    @Test
    fun rejectsAnImportTextBeyondTheBridgeLimit() {
        val failure =
            assertFailsWith<IllegalArgumentException> {
                CoreWasmNativeCodec.encodeImports(
                    listOf(rawImport(name = "x".repeat(16 * 1024 * 1024 + 1))),
                )
            }

        assertTrue(failure.message.orEmpty().contains("16777216"), failure.message.orEmpty())
    }

    @Test
    fun rejectsASignatureBeyondTheBridgeCountLimit() {
        val failure =
            assertFailsWith<IllegalArgumentException> {
                CoreWasmNativeCodec.encodeImports(
                    listOf(
                        rawImport(
                            signature =
                            RawFunctionSignature(
                                parameters = List(1_000_001) { RawValueType.I32 },
                            ),
                        ),
                    ),
                )
            }

        assertTrue(failure.message.orEmpty().contains("1000000"), failure.message.orEmpty())
    }

    @Test
    fun encodesAValidImport() {
        val bytes =
            CoreWasmNativeCodec.encodeImports(
                listOf(rawImport(signature = RawFunctionSignature(listOf(RawValueType.I32), listOf(RawValueType.I64)))),
            )

        assertTrue(bytes.isNotEmpty())
    }

    @Test
    fun rejectsTruncatedExportAndSignatureCountsBeforeAllocating() {
        // Declares 1_000_000 exports with 0 remaining bytes.
        val truncatedExports = byteArrayOf(0x40, 0x42, 0x0F, 0x00)
        val exportsFailure = assertIs<WasmlineCallResult.Failure>(
            CoreWasmNativeCodec.decodeExports(truncatedExports),
        )
        assertEquals(WasmlineErrorCode.INVALID_PAYLOAD, exportsFailure.failure.code)

        // Declares 1 export with empty name, kind=FUNCTION(0), hasSignature=1, paramsCount=1_000_000 and no param bytes.
        val truncatedSignature = byteArrayOf(
            1, 0, 0, 0, // export count = 1
            0, 0, 0, 0, // name length = 0
            0, // kind = FUNCTION
            1, // hasSignature = true
            0x40, 0x42, 0x0F, 0x00, // paramsCount = 1_000_000
        )
        val signatureFailure = assertIs<WasmlineCallResult.Failure>(
            CoreWasmNativeCodec.decodeExports(truncatedSignature),
        )
        assertEquals(WasmlineErrorCode.INVALID_PAYLOAD, signatureFailure.failure.code)
    }

    private fun rawImport(name: String = "imported", signature: RawFunctionSignature = RawFunctionSignature()): RawImport = RawImport(
        module = "env",
        name = name,
        signature = signature,
    ) { _, _ -> WasmlineCallResult.Success(emptyList<RawValue>()) }
}
