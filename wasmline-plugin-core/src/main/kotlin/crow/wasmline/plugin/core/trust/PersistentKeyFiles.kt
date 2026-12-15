package crow.wasmline.plugin.core.trust

import crow.wasmline.plugin.core.InternalWasmlineToolingApi
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/**
 * Writes signing key files with owner-only permissions where the host supports them.
 *
 * A signing key readable by other local users defeats the manifest signature, so
 * the private key is written with mode 0600 on POSIX hosts (via an atomic temp-file
 * replacement) and owner-only ACLs on Windows hosts. Existing symbolic links are
 * rejected to prevent redirecting key writes.
 *
 * Date: 2026-11-11
 * Author: crowforkotlin
 */
@InternalWasmlineToolingApi
public object PersistentKeyFiles {

    /**
     * Writes [privateKeyHex] to [file] and restricts it to the owner when possible.
     *
     * Rejects symbolic links. On POSIX hosts, writes to a newly created 0600 temp
     * file in the same directory and atomically replaces [file]. On Windows hosts
     * supporting [AclFileAttributeView], restricts the ACL to the current owner.
     */
    public fun writePrivateKey(file: File, privateKeyHex: String) {
        val path = file.toPath().toAbsolutePath()
        check(!Files.isSymbolicLink(path)) {
            "Refusing to write private key to symbolic link: $path"
        }
        val parent = path.parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        val prefix = ".${path.fileName}."
        val tempFile = if (supportsPosixAttributes(path)) {
            Files.createTempFile(
                parent,
                prefix,
                ".tmp",
                PosixFilePermissions.asFileAttribute(PRIVATE_KEY_PERMISSIONS),
            )
        } else {
            Files.createTempFile(parent, prefix, ".tmp").also { created ->
                restrictAclToOwner(created)
            }
        }
        try {
            Files.writeString(tempFile, privateKeyHex)
            try {
                Files.move(
                    tempFile,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Throwable) {
            runCatching { Files.deleteIfExists(tempFile) }
            throw error
        }
    }

    private fun restrictAclToOwner(path: Path) {
        val aclView = runCatching {
            Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        }.getOrNull() ?: return
        val owner = Files.getOwner(path)
        val entry = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(
                AclEntryPermission.READ_DATA,
                AclEntryPermission.WRITE_DATA,
                AclEntryPermission.APPEND_DATA,
                AclEntryPermission.READ_NAMED_ATTRS,
                AclEntryPermission.WRITE_NAMED_ATTRS,
                AclEntryPermission.READ_ATTRIBUTES,
                AclEntryPermission.WRITE_ATTRIBUTES,
                AclEntryPermission.DELETE,
                AclEntryPermission.READ_ACL,
                AclEntryPermission.WRITE_ACL,
                AclEntryPermission.SYNCHRONIZE,
            )
            .build()
        aclView.acl = listOf(entry)
    }

    private fun supportsPosixAttributes(path: Path): Boolean = runCatching {
        path.fileSystem.supportedFileAttributeViews().contains("posix")
    }.getOrDefault(false)

    private val PRIVATE_KEY_PERMISSIONS: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")
}
