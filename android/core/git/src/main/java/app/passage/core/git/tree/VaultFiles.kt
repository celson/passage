package app.passage.core.git.tree

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Writes vault files so that an interrupted write never leaves a truncated secret behind. */
object VaultFiles {

    const val TEMP_PREFIX = ".passage-"
    const val TEMP_SUFFIX = ".tmp"

    /**
     * Writes [bytes] to a temporary file next to [target] and renames it into place. With
     * [replace] false an existing [target] is kept and the call fails.
     */
    fun writeAtomically(target: File, bytes: ByteArray, replace: Boolean) {
        val directory = requireNotNull(target.absoluteFile.parentFile)
        directory.mkdirs()
        val temp = File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, directory)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            if (replace) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } else {
                Files.move(temp.toPath(), target.toPath())
            }
        } finally {
            temp.delete()
        }
    }
}
