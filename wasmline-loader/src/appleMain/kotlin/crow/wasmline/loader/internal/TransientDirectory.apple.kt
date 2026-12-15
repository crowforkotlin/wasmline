@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package crow.wasmline.loader.internal

import okio.FileSystem
import okio.Path
import platform.posix.chmod
import platform.posix.mkdir

/** Creates a transient directory with owner-only (`0700`) permissions on Apple native hosts. */
internal actual fun createNativeHardenedTransientDirectory(fileSystem: FileSystem, directory: Path) {
    if (fileSystem === FileSystem.SYSTEM) {
        directory.parent?.let { fileSystem.createDirectories(it) }
        if (mkdir(directory.toString(), 0x1C0u.toUShort()) == 0) {
            chmod(directory.toString(), 0x1C0u.toUShort())
            return
        }
    }
    fileSystem.createDirectories(directory, mustCreate = true)
    chmod(directory.toString(), 0x1C0u.toUShort())
}
