package crow.wasmline.gradle.tasks

import crow.wasmline.WasmlineExecutionModel
import crow.wasmline.WasmlineInvocationProtocol
import crow.wasmline.gradle.trust.WasmlineTrustedPublicKeySpecCodec
import org.gradle.api.tasks.Internal
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WasmlineGenerateTrustedKeysTaskTest {
    @Test
    fun escapesDollarSignInGeneratedKotlinStringLiterals() {
        val root = createTempDirectory("wasmline-trusted-keys-test").toFile()
        try {
            val project = ProjectBuilder.builder().withProjectDir(root).build()
            val task = project.tasks.register("generateKeys", WasmlineGenerateTrustedKeysTask::class.java).get()
            val outputDir = File(root, "generated")
            val spec = WasmlineTrustedPublicKeySpecCodec.inline(
                algorithm = "Ed25519",
                keyId = "prod\$key",
                publicKeyHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            )
            task.inlinePublicKeySpecs.set(listOf(spec))
            task.publicKeyFileSpecs.set(emptyList())
            task.kotlinPackage.set("crow.test.trust")
            task.objectName.set("TestTrustedKeys")
            task.outputDirectory.set(outputDir)

            task.generate()

            val generated = File(outputDir, "crow/test/trust/TestTrustedKeys.kt").readText()
            assertTrue(generated.contains("keyId = \"prod\\\$key\""), generated)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun witBindingsTaskRefusesToDeleteUnmarkedOutputDirectory() {
        val root = createTempDirectory("wasmline-wit-bindings-safety").toFile()
        try {
            val project = ProjectBuilder.builder().withProjectDir(root).build()
            val task = project.tasks.register("genWit", WasmlineGenerateWitBindingsTask::class.java).get()
            val outputDir = File(root, "user-dir").apply { mkdirs() }
            val userFile = File(outputDir, "keep-me.txt").apply { writeText("important") }

            task.outputDirectory.set(outputDir)
            task.executionModel.set(WasmlineExecutionModel.COMPONENT_MODEL)
            task.invocationProtocol.set(WasmlineInvocationProtocol.WASMLINE_SERVICE)
            task.world.set("plugin")
            task.kotlinImports.set("")
            task.witBindgenVersion.set("0.0.0")
            task.platform.set("linux-x86_64")
            task.autoDownload.set(false)

            assertFailsWith<IllegalArgumentException> {
                task.generate()
            }
            assertTrue(userFile.isFile, "User file must not be deleted before marker verification")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aotBuildTaskMarksNonCacheAffectingOptionsAsInternal() {
        val autoDownloadGetter = WasmlineAotBuildTask::class.java.getMethod("getAutoDownload")
        val maxParallelGetter = WasmlineAotBuildTask::class.java.getMethod("getMaxParallelCompilations")
        assertTrue(autoDownloadGetter.isAnnotationPresent(Internal::class.java))
        assertTrue(maxParallelGetter.isAnnotationPresent(Internal::class.java))
    }
}
