package crow.wasmline.loader.internal

import android.system.Os
import okio.FileSystem
import okio.Path

/** Creates a transient directory with owner-only permissions on the Android file system. */
internal actual fun createHardenedTransientDirectory(fileSystem: FileSystem, directory: Path) {
    if (fileSystem === FileSystem.SYSTEM) {
        directory.parent?.let { fileSystem.createDirectories(it) }
        val created = runCatching {
            Os.mkdir(directory.toString(), 0x1C0)
            true
        }.getOrDefault(false)
        if (created) return
    }
    fileSystem.createDirectories(directory, mustCreate = true)
    runCatching { Os.chmod(directory.toString(), 0x1C0) }
}
