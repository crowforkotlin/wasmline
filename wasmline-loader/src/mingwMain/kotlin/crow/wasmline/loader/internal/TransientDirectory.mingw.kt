package crow.wasmline.loader.internal

import okio.FileSystem
import okio.Path

/** Creates a transient directory on Windows native hosts where POSIX modes do not apply. */
internal actual fun createNativeHardenedTransientDirectory(fileSystem: FileSystem, directory: Path) {
    fileSystem.createDirectories(directory, mustCreate = true)
}
