package crow.wasmline.loader.internal

internal fun browserHostPathExists(path: String): Boolean = false

internal fun browserHostFileSize(path: String): Nothing? = null

internal fun browserReadHostFileBytes(path: String, maxBytes: Long): HostFileReadResult = HostFileReadResult.Failed

internal fun browserResolveHostArtifactPath(manifestPath: String, artifactRelativePath: String): String = artifactRelativePath

internal fun browserWriteHostFileBytes(path: String, bytes: ByteArray): Boolean = false

internal fun browserHostMkdirs(path: String): Boolean = false

internal fun browserHostDeleteFile(path: String): Boolean = false

internal fun browserHostCurrentTimeMs(): Long = browserSystemEpochMsClock()
