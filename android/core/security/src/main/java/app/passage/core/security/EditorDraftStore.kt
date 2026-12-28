package app.passage.core.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/** What a draft belongs to: the secret at [existingPath], or a new one in [folder] when it is null. */
data class SavedDraft(val existingPath: String?, val folder: String)

/** Unsaved edits, kept until the user saves or discards them. */
interface DraftStore {
    /** Drafts that can be opened, newest first. Follows [save] and [delete], see also [refresh]. */
    val savedDrafts: StateFlow<List<SavedDraft>>

    /** Reads [savedDrafts] again, which is needed after unlocking the vault. */
    fun refresh()

    /** Null when there is no draft for [key], or it cannot be read. */
    fun load(key: String): ByteArray?
    fun save(key: String, draft: ByteArray)
    fun delete(key: String)

    /** Runs [action] right before the vault locks: see [VaultLock.beforeLock]. */
    fun setBeforeLock(action: (() -> Boolean)?)

    /** See [VaultLock.onLockUnblocked]. */
    fun onLockUnblocked()

    companion object {
        private const val EDIT_PREFIX = "edit:"
        private const val NEW_PREFIX = "new:"

        /** Key of the draft of an existing secret. */
        fun editKey(relativePath: String) = EDIT_PREFIX + relativePath

        /** Key of the draft of a secret being created in [folder]. */
        fun newKey(folder: String) = NEW_PREFIX + folder

        internal fun parseKey(key: String): SavedDraft? = when {
            key.startsWith(EDIT_PREFIX) -> {
                val path = key.removePrefix(EDIT_PREFIX)
                SavedDraft(existingPath = path, folder = path.substringBeforeLast('/', ""))
            }
            key.startsWith(NEW_PREFIX) -> SavedDraft(existingPath = null, folder = key.removePrefix(NEW_PREFIX))
            else -> null
        }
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

    private val _savedDrafts = MutableStateFlow<List<SavedDraft>>(emptyList())
    override val savedDrafts: StateFlow<List<SavedDraft>> = _savedDrafts.asStateFlow()

    override fun refresh() {
        purgeExpired()
        _savedDrafts.value = dir.listFiles().orEmpty()
            .sortedByDescending { it.lastModified() }
            .mapNotNull { file -> read(file)?.let { DraftStore.parseKey(it.key) } }
            // A leftover temporary file may repeat a draft
            .distinct()
    }

    override fun load(key: String): ByteArray? {
        purgeExpired()
        return read(fileFor(key))?.takeIf { it.key == key }?.draft
    }

    override fun save(key: String, draft: ByteArray) {
        vaultLock.writeEncrypted(fileFor(key), encode(key, draft))
        refresh()
    }

    override fun delete(key: String) {
        fileFor(key).delete()
        refresh()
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

    private class Entry(val key: String, val draft: ByteArray)

    /** The key goes inside the encrypted content, since the file name is only its hash. */
    private fun encode(key: String, draft: ByteArray): ByteArray {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(keyBytes.size)
            out.write(keyBytes)
            out.write(draft)
        }
        return bytes.toByteArray()
    }

    private fun read(file: File): Entry? = runCatching {
        vaultLock.readEncrypted(file)?.let { content ->
            DataInputStream(ByteArrayInputStream(content)).use { input ->
                val keySize = input.readInt()
                check(keySize in 0..input.available())
                val key = ByteArray(keySize).also { input.readFully(it) }.toString(Charsets.UTF_8)
                Entry(key, input.readBytes())
            }
        }
    }.getOrNull()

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
