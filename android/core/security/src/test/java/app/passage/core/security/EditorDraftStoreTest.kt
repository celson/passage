package app.passage.core.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class EditorDraftStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val draft = "senha secreta".toByteArray()
    private var now = System.currentTimeMillis()
    private lateinit var keysDir: File
    private lateinit var draftsDir: File
    private lateinit var vaultLock: VaultLock
    private lateinit var store: EditorDraftStore

    @Before
    fun setUp() {
        keysDir = tmp.newFolder("keys")
        draftsDir = File(keysDir, "drafts")
        vaultLock = VaultLock(keysDir)
        store = EditorDraftStore(draftsDir, vaultLock) { now }
        unlock()
    }

    /** A software cipher stands in for the Keystore one that the user authorizes. */
    private fun unlock() {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = SecretKeySpec(ByteArray(32), "AES")
        if (vaultLock.isInitialized) {
            val wrapped = File(keysDir, "vault.key").readBytes()
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped, 0, 12))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, key)
        }
        vaultLock.unlock(cipher)
    }

    @Test
    fun aDraftIsEncryptedAndReadableAfterUnlockingAgain() {
        store.save("edit:web/site", draft)
        val onDisk = draftsDir.listFiles()!!.single()
        assertFalse(onDisk.readBytes().toString(Charsets.ISO_8859_1).contains("senha secreta"))

        vaultLock.lock()
        assertNull(store.load("edit:web/site"))

        unlock()
        assertArrayEquals(draft, store.load("edit:web/site"))
        assertNull(store.load("edit:web/other"))
    }

    @Test
    fun deletesOnlyTheGivenDraft() {
        store.save("a", draft)
        store.save("b", draft)
        store.delete("a")
        assertNull(store.load("a"))
        assertArrayEquals(draft, store.load("b"))
    }

    @Test
    fun listsDraftsNewestFirst() {
        store.save(DraftStore.editKey("web/site"), draft)
        draftsDir.listFiles()!!.single().setLastModified(now - 60_000L)
        store.save(DraftStore.newKey("casa"), draft)

        val new = SavedDraft(existingPath = null, folder = "casa")
        val edit = SavedDraft(existingPath = "web/site", folder = "web")
        assertEquals(listOf(new, edit), store.savedDrafts.value)

        store.delete(DraftStore.newKey("casa"))
        assertEquals(listOf(edit), store.savedDrafts.value)
    }

    @Test
    fun listsDraftsAgainAfterUnlocking() {
        store.save(DraftStore.newKey(""), draft)
        vaultLock.lock()
        store.refresh()
        assertEquals(emptyList<SavedDraft>(), store.savedDrafts.value)

        unlock()
        store.refresh()
        assertEquals(listOf(SavedDraft(existingPath = null, folder = "")), store.savedDrafts.value)
    }

    @Test
    fun draftsExpire() {
        store.save("a", draft)
        now += EditorDraftStore.MAX_AGE_MS - 60_000L
        assertArrayEquals(draft, store.load("a"))
        now += 120_000L
        assertNull(store.load("a"))
        assertEquals(0, draftsDir.listFiles()!!.size)
    }

    @Test
    fun aDraftCanStillBeWrittenRightBeforeLocking() {
        store.setBeforeLock {
            store.save("a", draft)
            true
        }
        vaultLock.lock()
        assertEquals(VaultLock.State.LOCKED, vaultLock.state.value)

        store.setBeforeLock(null)
        unlock()
        assertArrayEquals(draft, store.load("a"))
    }

    @Test
    fun screenOffLocksAtOnceWhenNothingWouldBeLost() {
        vaultLock.onScreenOff()
        assertEquals(VaultLock.State.LOCKED, vaultLock.state.value)
    }

    @Test
    fun screenOffWaitsUntilNothingWouldBeLost() {
        var safe = false
        store.setBeforeLock { safe }
        vaultLock.onScreenOff()
        store.onLockUnblocked()
        assertEquals(VaultLock.State.UNLOCKED, vaultLock.state.value)

        safe = true
        store.onLockUnblocked()
        assertEquals(VaultLock.State.LOCKED, vaultLock.state.value)
    }

    @Test
    fun finishingASaveWithTheScreenOnDoesNotLock() {
        store.onLockUnblocked()
        assertEquals(VaultLock.State.UNLOCKED, vaultLock.state.value)
    }

    @Test
    fun theDeadlineLocksWhileScreenOffWaits() {
        store.setBeforeLock { false }
        vaultLock.onScreenOff()
        vaultLock.lock()
        assertEquals(VaultLock.State.LOCKED, vaultLock.state.value)
    }

    @Test
    fun locksEvenIfTheDraftCannotBeWritten() {
        store.setBeforeLock { error("disk full") }
        vaultLock.lock()
        assertEquals(VaultLock.State.LOCKED, vaultLock.state.value)
    }
}
