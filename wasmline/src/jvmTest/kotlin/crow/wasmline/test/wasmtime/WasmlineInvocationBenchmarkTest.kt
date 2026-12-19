package crow.wasmline.test.wasmtime

import crow.wasmline.RawValue
import crow.wasmline.WasmlineArtifactFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WasmlineInvocationBenchmarkTest {
    @Test
    fun acceptsOnlyPrecompiledAotSuffixes() {
        assertEquals(WasmlineArtifactFormat.CWASM, WasmlineInvocationBenchmark.aotFormat("plugin.cwasm"))
        assertEquals(WasmlineArtifactFormat.PWASM, WasmlineInvocationBenchmark.aotFormat("plugin.pwasm"))
        assertFailsWith<IllegalArgumentException> {
            WasmlineInvocationBenchmark.aotFormat("plugin.wasm")
        }
    }

    @Test
    fun extractsCoreMarkScoreFromSingleF32Result() {
        assertEquals(123.5f, WasmlineInvocationBenchmark.coreMarkScore(listOf(RawValue.F32(123.5f))))
        assertNull(WasmlineInvocationBenchmark.coreMarkScore(emptyList()))
        assertNull(WasmlineInvocationBenchmark.coreMarkScore(listOf(RawValue.I32(1))))
        assertNull(
            WasmlineInvocationBenchmark.coreMarkScore(
                listOf(RawValue.F32(1f), RawValue.F32(2f)),
            ),
        )
    }

    @Test
    fun parsesLinuxVmHwmInKibibytes() {
        assertEquals(
            123456L,
            WasmlineInvocationBenchmark.parseLinuxPeakRssKiB(
                "Name:\tjava\nVmRSS:\t123 kB\nVmHWM:\t123456 kB\n",
            ),
        )
        assertNull(WasmlineInvocationBenchmark.parseLinuxPeakRssKiB("Name:\tjava\nVmRSS:\t123 kB\n"))
    }
}
