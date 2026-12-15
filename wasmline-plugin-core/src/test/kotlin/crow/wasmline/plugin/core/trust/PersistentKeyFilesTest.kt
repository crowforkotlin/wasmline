package crow.wasmline.plugin.core.trust

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class PersistentKeyFilesTest {
    @Test
    fun rejectsWritingToExistingSymbolicLink() {
        val root = createTempDirectory("wasmline-key-symlink").toFile()
        try {
            val target = File(root, "target.key").apply { writeText("original") }
            val link = File(root, "link.key").toPath()
            runCatching { Files.createSymbolicLink(link, target.toPath()) }.onFailure { return }

            assertFailsWith<IllegalStateException> {
                PersistentKeyFiles.writePrivateKey(link.toFile(), "abcdef")
            }
            assertEquals("original", target.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun replacesExistingFileAtomicallyWithOwnerOnlyPermissions() {
        val root = createTempDirectory("wasmline-key-atomic").toFile()
        try {
            val keyFile = File(root, "ed25519_private.key").apply { writeText("old-key") }
            val posix = runCatching {
                Files.getFileStore(root.toPath()).supportsFileAttributeView("posix")
            }.getOrDefault(false)
            if (posix) {
                Files.setPosixFilePermissions(
                    keyFile.toPath(),
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ,
                        PosixFilePermission.OTHERS_READ,
                    ),
                )
            }

            PersistentKeyFiles.writePrivateKey(keyFile, "new-secret-key")

            assertEquals("new-secret-key", keyFile.readText())
            if (posix) {
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(keyFile.toPath()),
                )
            }
            assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        } finally {
            root.deleteRecursively()
        }
    }
}
