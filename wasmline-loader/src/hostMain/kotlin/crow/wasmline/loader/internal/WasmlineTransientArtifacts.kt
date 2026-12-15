package crow.wasmline.loader.internal

import crow.wasmline.WasmlineLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Tracks artifact files that the loader materialized only so the runtime could open them.
 *
 * A remote artifact always reaches the runtime as a file path. When the caller
 * supplies its own [crow.wasmline.loader.WasmlineCache], the loader must not keep
 * a durable copy in its built-in cache directory, so it stages the verified bytes
 * in a transient directory instead and removes the file once the load completes.
 *
 * Date: 2026-11-11
 * Author: crowforkotlin
 */
internal object WasmlineTransientArtifacts {
    private val lock = Mutex()
    private val paths = mutableMapOf<String, String>()
    private val platformKeys = mutableSetOf<String>()

    /** Records [path] and its staging [directoryPath] so both are deleted after the load. */
    suspend fun register(path: String, directoryPath: String) {
        withContext(NonCancellable) {
            lock.withLock { paths[path] = directoryPath }
        }
    }

    /** Records a platform in-memory cache [key] that must be evicted after the load completes. */
    suspend fun registerPlatformTransient(key: String) {
        withContext(NonCancellable) {
            lock.withLock { platformKeys.add(key) }
        }
    }

    /** Deletes [path] and its empty staging directory when it was registered; other paths are ignored. */
    suspend fun deleteIfTransient(path: String) {
        withContext(NonCancellable) {
            val isPlatformTransient = lock.withLock { platformKeys.remove(path) }
            if (isPlatformTransient) {
                evictPlatformResolvedArtifact(path)
                return@withContext
            }
            val directoryPath = lock.withLock { paths.remove(path) } ?: return@withContext
            if (hostDeleteFile(path)) {
                hostDeleteFile(directoryPath)
                return@withContext
            }
            WasmlineLog.logger?.debug("[WasmlineTransientArtifacts] Staged artifact could not be removed: $path")
        }
    }
}
