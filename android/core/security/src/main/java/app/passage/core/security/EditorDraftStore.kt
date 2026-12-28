package app.passage.core.security

import java.io.File
import java.security.MessageDigest

/** Unsaved edits, kept until the user saves or discards them. */
interface DraftStore {
    /** Null when there is no draft for [key], or it cannot be read. */
    fun load(key: String): ByteArray?
    fun save(key: String, draft: ByteArray)
    fun delete(key: String)

    /** Runs [action] right before the vault locks: see [VaultLock.beforeLock]. */
    fun setBeforeLock(action: (() -> Boolean)?)

    /** See [VaultLock.onLockUnblocked]. */
    fun onLockUnblocked()

    companion object {
        /** Key of the draft of an existing secret. */
        fun editKey(relativePath: String) = "edit:$relativePath"

        /** Key of the draft of a secret being created in [folder]. */
        fun newKey(folder: String) = "new:$folder"
    }
}

/**
 * Drafts encrypted under [VaultLock], in the directory of the files it protects: outside the vault
 * clone, so they are never synced, out of backups, and gone when the vault is reset.
 */
class EditorDraftStore internal constructor(
    private val dir: File,
    private val vaultLock: VaultLock,
    private val now: () -> Long
) : DraftStore {

    constructor(keysDir: File, vaultLock: VaultLock) :
        this(File(keysDir, DIR_NAME), vaultLock, System::currentTimeMillis)

    override fun load(key: String): ByteArray? {
        purgeExpired()
        return runCatching { vaultLock.readEncrypted(fileFor(key)) }.getOrNull()
    }

    override fun save(key: String, draft: ByteArray) = vaultLock.writeEncrypted(fileFor(key), draft)

    override fun delete(key: String) {
        fileFor(key).delete()
    }

    override fun setBeforeLock(action: (() -> Boolean)?) {
        vaultLock.beforeLock = action
    }

    override fun onLockUnblocked() = vaultLock.onLockUnblocked()

    /** Works while the vault is locked: only the age of the files matters. */
    fun purgeExpired() {
        val oldest = now() - MAX_AGE_MS
        dir.listFiles()?.filter { it.lastModified() < oldest }?.forEach { it.delete() }
    }

    /** The key holds a secret's path, which may be too long or invalid as a file name. */
    private fun fileFor(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return File(dir, hash.joinToString("") { "%02x".format(it) })
    }

    companion object {
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        private const val DIR_NAME = "drafts"
    }
}
