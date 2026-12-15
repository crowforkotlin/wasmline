package crow.wasmline.loader.internal

import okio.FileSystem
import okio.Path

/** Creates a transient directory with owner-only permissions on POSIX native targets. */
internal actual fun createHardenedTransientDirectory(fileSystem: FileSystem, directory: Path) {
    createNativeHardenedTransientDirectory(fileSystem, directory)
}

internal expect fun createNativeHardenedTransientDirectory(fileSystem: FileSystem, directory: Path)
