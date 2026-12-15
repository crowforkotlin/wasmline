package crow.wasmline.plugin.core.toolchain

import org.apache.commons.compress.archivers.zip.UnixStat
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SecureArchiveExtractorTest {
    @Test
    fun extractsFilesInsideDestination() = withArchiveDirectory { root ->
        val archive = File(root, "tool.zip")
        writeZip(archive, "package/bin/tool" to "content")
        val destination = File(root, "output")

        SecureArchiveExtractor.extract(archive, ToolDistribution.ZIP, destination)

        assertEquals("content", File(destination, "package/bin/tool").readText())
    }

    @Test
    fun rejectsZipTraversal() = withArchiveDirectory { root ->
        val archive = File(root, "tool.zip")
        writeZip(archive, "../escaped" to "content")
        val destination = File(root, "output")

        assertFailsWith<IllegalArgumentException> {
            SecureArchiveExtractor.extract(archive, ToolDistribution.ZIP, destination)
        }
        assertFalse(File(root, "escaped").exists())
    }

    @Test
    fun rejectsZipUnixSymlinks() = withArchiveDirectory { root ->
        val archive = File(root, "symlink.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            val entry = ZipArchiveEntry("package/link").apply {
                unixMode = UnixStat.LINK_FLAG or 0b111_111_111
            }
            zip.putArchiveEntry(entry)
            zip.write("/etc/passwd".encodeToByteArray())
            zip.closeArchiveEntry()
        }
        val destination = File(root, "output")

        assertFailsWith<IllegalArgumentException> {
            SecureArchiveExtractor.extract(archive, ToolDistribution.ZIP, destination)
        }
        assertFalse(File(destination, "package/link").exists())
    }

    private fun writeZip(archive: File, vararg entries: Pair<String, String>) {
        ZipOutputStream(archive.outputStream()).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }
}

private inline fun withArchiveDirectory(block: (File) -> Unit) {
    val directory = createTempDirectory("wasmline-archive-test").toFile()
    try {
        block(directory)
    } finally {
        directory.deleteRecursively()
    }
}
