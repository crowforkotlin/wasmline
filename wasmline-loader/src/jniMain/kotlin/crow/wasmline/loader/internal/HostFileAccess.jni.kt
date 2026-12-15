package crow.wasmline.loader.internal

import java.io.ByteArrayOutputStream
import java.io.File

internal actual fun hostPathExists(path: String): Boolean = File(path).exists()

internal actual fun hostFileSize(path: String): Long? = runCatching {
    File(path).takeIf(File::isFile)?.length()
}.getOrNull()

internal actual fun readHostFileBytes(path: String, maxBytes: Long): HostFileReadResult {
    if (maxBytes < 0) return HostFileReadResult.SizeExceeded
    return runCatching {
        val file = File(path)
        if (!file.isFile) return HostFileReadResult.Failed
        file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val toRead = minOf(buffer.size.toLong(), maxBytes - total + 1L).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read < 0) break
                total += read
                if (total > maxBytes) return HostFileReadResult.SizeExceeded
                out.write(buffer, 0, read)
            }
            HostFileReadResult.Bytes(out.toByteArray())
        }
    }.getOrDefault(HostFileReadResult.Failed)
}

internal actual fun resolveHostArtifactPath(manifestPath: String, artifactRelativePath: String): String {
    val artifactFile = File(artifactRelativePath)
    if (artifactFile.isAbsolute || WINDOWS_ABSOLUTE_PATH.matches(artifactRelativePath)) {
        return artifactFile.path
    }
    return File(File(manifestPath).parentFile ?: File("."), artifactRelativePath).path
}

private val WINDOWS_ABSOLUTE_PATH = Regex("^[A-Za-z]:[\\\\/].*")

internal actual fun writeHostFileBytes(path: String, bytes: ByteArray): Boolean = runCatching {
    val file = File(path)
    file.parentFile?.mkdirs()
    file.writeBytes(bytes)
    true
}.getOrDefault(false)

internal actual fun hostMkdirs(path: String): Boolean = runCatching { File(path).mkdirs() || File(path).isDirectory }.getOrDefault(false)

internal actual fun hostDeleteFile(path: String): Boolean = runCatching { File(path).delete() }.getOrDefault(false)

internal actual fun hostCurrentTimeMs(): Long = System.currentTimeMillis()
