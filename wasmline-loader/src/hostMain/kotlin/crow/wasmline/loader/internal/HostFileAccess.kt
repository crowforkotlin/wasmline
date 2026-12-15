package crow.wasmline.loader.internal

/** Returns whether [path] exists on the host filesystem. */
internal expect fun hostPathExists(path: String): Boolean

/** Returns the regular-file size at [path], or `null` when it is unavailable. */
internal expect fun hostFileSize(path: String): Long?

/** Represents the outcome of a bounded host file read. */
internal sealed interface HostFileReadResult {
    /** File contents within the configured byte limit. */
    data class Bytes(val bytes: ByteArray) : HostFileReadResult

    /** The file exceeded the configured byte limit. */
    data object SizeExceeded : HostFileReadResult

    /** The file could not be read or is not a regular file. */
    data object Failed : HostFileReadResult
}

/** Reads at most [maxBytes] from [path] without buffering unbounded input into memory. */
internal expect fun readHostFileBytes(path: String, maxBytes: Long): HostFileReadResult

/** Resolves a package-relative [artifactRelativePath] against [manifestPath]. */
internal expect fun resolveHostArtifactPath(manifestPath: String, artifactRelativePath: String): String

/**
 * Write [bytes] to the file at [path], creating parent directories as needed.
 * Returns `true` on success, `false` on failure.
 */
internal expect fun writeHostFileBytes(path: String, bytes: ByteArray): Boolean

/**
 * Create the directory at [path] including any necessary parent directories.
 * Returns `true` if the directory exists after the call, `false` otherwise.
 */
internal expect fun hostMkdirs(path: String): Boolean

/**
 * Delete the file at [path]. Returns `true` if the file was deleted, `false` otherwise.
 */
internal expect fun hostDeleteFile(path: String): Boolean

/** Returns the current wall-clock time in milliseconds since epoch. */
internal expect fun hostCurrentTimeMs(): Long
