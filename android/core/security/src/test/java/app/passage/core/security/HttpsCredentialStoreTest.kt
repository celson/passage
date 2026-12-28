package app.passage.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class HttpsCredentialStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun credentialsAreEncryptedAndNeedTheVaultUnlocked() {
        val keysDir = tmp.newFolder("keys")
        val lock = VaultLock(keysDir)
        val store = HttpsCredentialStore(keysDir, lock)
        val credentials = HttpsCredentials("ana", "ghp_segredo")
        assertThrows(VaultLockedException::class.java) { store.save(credentials) }

        lock.unlock(Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(32), "AES")) })
        assertNull(store.load())
        store.save(credentials)
        assertEquals("ana" to "ghp_segredo", store.load()!!.let { it.username to it.password })
        val onDisk = File(keysDir, "https_credentials.enc").readText(Charsets.ISO_8859_1)
        assertFalse("ghp_segredo" in onDisk)

        lock.lock()
        assertThrows(VaultLockedException::class.java) { store.load() }

        store.clear()
        assertNull(store.load())
    }
}
