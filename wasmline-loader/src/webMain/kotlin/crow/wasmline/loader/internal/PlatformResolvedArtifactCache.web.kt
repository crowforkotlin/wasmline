@file:OptIn(crow.wasmline.InternalWasmlineRuntimeApi::class)

package crow.wasmline.loader.internal

import crow.wasmline.WasmlineWeb

private data class CachedWebArtifact(val identity: Any, val sizeBytes: Long)

private val loaderVerifiedArtifacts = LinkedHashMap<String, CachedWebArtifact>()
private var totalCachedBytes: Long = 0L

internal actual fun platformResolvedArtifactExists(key: String): Boolean {
    val entry = loaderVerifiedArtifacts[key] ?: return false
    if (WasmlineWeb.bytesIdentity(key) === entry.identity) {
        // Refresh LRU order on hit.
        loaderVerifiedArtifacts.remove(key)
        loaderVerifiedArtifacts[key] = entry
        return true
    }
    loaderVerifiedArtifacts.remove(key)
    totalCachedBytes = (totalCachedBytes - entry.sizeBytes).coerceAtLeast(0L)
    return false
}

internal actual fun cachePlatformResolvedArtifact(key: String, bytes: ByteArray, maxCacheBytes: Long): Boolean {
    loaderVerifiedArtifacts.remove(key)?.let { previous ->
        totalCachedBytes = (totalCachedBytes - previous.sizeBytes).coerceAtLeast(0L)
    }
    val incomingSize = bytes.size.toLong()
    val iterator = loaderVerifiedArtifacts.entries.iterator()
    while (iterator.hasNext() && totalCachedBytes + incomingSize > maxCacheBytes) {
        val (oldestKey, oldestEntry) = iterator.next()
        iterator.remove()
        totalCachedBytes = (totalCachedBytes - oldestEntry.sizeBytes).coerceAtLeast(0L)
        if (WasmlineWeb.bytesIdentity(oldestKey) === oldestEntry.identity) {
            WasmlineWeb.invalidate(oldestKey)
        }
    }
    WasmlineWeb.registerBytes(key, bytes)
    val identity = requireNotNull(WasmlineWeb.bytesIdentity(key))
    loaderVerifiedArtifacts[key] = CachedWebArtifact(identity = identity, sizeBytes = incomingSize)
    totalCachedBytes += incomingSize
    return true
}

internal actual fun evictPlatformResolvedArtifact(key: String) {
    val entry = loaderVerifiedArtifacts.remove(key) ?: return
    totalCachedBytes = (totalCachedBytes - entry.sizeBytes).coerceAtLeast(0L)
    if (WasmlineWeb.bytesIdentity(key) === entry.identity) {
        WasmlineWeb.invalidate(key)
    }
}
