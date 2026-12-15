package crow.wasmline.loader.internal

import okio.FileSystem
import okio.Path
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

/** Creates a transient directory atomically with owner-only permissions on POSIX file systems. */
internal actual fun createHardenedTransientDirectory(fileSystem: FileSystem, directory: Path) {
    if (fileSystem === FileSystem.SYSTEM) {
        val nioPath = Paths.get(directory.toString())
        nioPath.parent?.let { Files.createDirectories(it) }
        try {
            val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
            Files.createDirectory(nioPath, ownerOnly)
            return
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem (e.g. Windows): fall through to standard directory creation.
        }
    }
    fileSystem.createDirectories(directory, mustCreate = true)
    runCatching {
        Files.setPosixFilePermissions(Paths.get(directory.toString()), PosixFilePermissions.fromString("rwx------"))
    }
}
