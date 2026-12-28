package app.passage.core.git.tree

import java.io.File

/**
 * Resolves secret paths inside the vault. Paths come from the UI and from the repository content,
 * so `..` segments and symlinks committed to a malicious remote must not lead outside the vault.
 */
object VaultPaths {

    /**
     * Returns the canonical file for [relativePath], or throws [SecurityException] if it is not
     * strictly inside [vaultDir] (after following symlinks) or lies within `.git`.
     */
    fun resolve(vaultDir: File, relativePath: String): File {
        val root = vaultDir.canonicalFile
        val target = File(root, relativePath).canonicalFile
        val relative = target.relativeToOrNull(root)
        if (relative == null || relative.path.isEmpty() || relative.path.split(File.separatorChar).first() == "..") {
            throw SecurityException("Caminho fora do cofre: $relativePath")
        }
        if (relative.path.split(File.separatorChar).any { it == ".git" }) {
            throw SecurityException("Caminho protegido: $relativePath")
        }
        return target
    }

    /**
     * Like [resolve], but a symlink in the last segment is not followed: the result is the entry
     * itself. Deleting must use this, or it would delete the secret the link points to.
     */
    fun resolveEntry(vaultDir: File, relativePath: String): File {
        val entry = File(relativePath)
        if (entry.name.isEmpty() || entry.name == "." || entry.name == ".." || entry.name == ".git") {
            throw SecurityException("Caminho inválido: $relativePath")
        }
        val parent = entry.parentFile?.let { resolve(vaultDir, it.path) } ?: vaultDir.canonicalFile
        return File(parent, entry.name)
    }
}
