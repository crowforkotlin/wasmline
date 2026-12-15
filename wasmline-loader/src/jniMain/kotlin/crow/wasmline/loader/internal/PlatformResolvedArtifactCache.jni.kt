package crow.wasmline.loader.internal

internal actual fun platformResolvedArtifactExists(key: String): Boolean = false

internal actual fun cachePlatformResolvedArtifact(key: String, bytes: ByteArray, maxCacheBytes: Long): Boolean = false

internal actual fun evictPlatformResolvedArtifact(key: String) = Unit
