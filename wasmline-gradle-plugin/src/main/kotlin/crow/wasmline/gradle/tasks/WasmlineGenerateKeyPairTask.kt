package crow.wasmline.gradle.tasks

import crow.wasmline.plugin.core.manifest.ManifestKeyGenerator
import crow.wasmline.plugin.core.trust.PersistentKeyFiles
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Generates an Ed25519 manifest signing key pair in [keyDirectory] without
 * printing the private key to build logs.
 */
internal abstract class WasmlineGenerateKeyPairTask : DefaultTask() {
    @get:OutputDirectory
    abstract val keyDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val directory = keyDirectory.get().asFile
        directory.mkdirs()
        val privateKeyFile = File(directory, PRIVATE_KEY_FILE_NAME)
        val publicKeyFile = File(directory, PUBLIC_KEY_FILE_NAME)
        check(!privateKeyFile.exists() && !publicKeyFile.exists()) {
            "Refusing to overwrite existing signing keys in ${directory.absolutePath}. " +
                "Remove both key files explicitly to rotate the signing identity."
        }
        val keyPair = ManifestKeyGenerator.generate()
        PersistentKeyFiles.writePrivateKey(privateKeyFile, keyPair.privateKeyHex)
        publicKeyFile.writeText(keyPair.publicKeyHex)
        logger.warn("---------------- ----------------------------------------------------------------")
        logger.warn("    ALGORITHM: Ed25519")
        logger.warn("    PUBLIC KEY: ${keyPair.publicKeyHex}")
        logger.warn("    PRIVATE KEY FILE: ${privateKeyFile.absolutePath}")
        logger.warn("    $KEY_DIRECTORY_NOTICE")
        logger.warn("---------------- ----------------------------------------------------------------")
    }

    private companion object {
        const val PRIVATE_KEY_FILE_NAME = "ed25519_private.key"
        const val PUBLIC_KEY_FILE_NAME = "ed25519_public.key"
        const val KEY_DIRECTORY_NOTICE = "Signing keys are written to the key directory; " +
            "the private key is not printed so build logs cannot capture it."
    }
}
