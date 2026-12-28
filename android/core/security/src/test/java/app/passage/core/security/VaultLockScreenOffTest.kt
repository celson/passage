package app.passage.core.security

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class VaultLockScreenOffTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var vaultLock: VaultLock

    @Before
    fun unlock() {
        vaultLock = VaultLock(tmp.newFolder("keys"))
        // Stands in for the Keystore cipher the user authorizes
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(32), "AES"))
        vaultLock.unlock(cipher)
        assertEquals(VaultLock.State.UNLOCKED, vaultLock.state.value)
    }

    @Test
    fun locksAtOnceWithoutUnsavedEdits() {
        vaultLock.onScreenOff()
        assertEquals(VaultLock.State.LOCKED, vaultLock.state.value)
    }

    @Test
    fun leavesUnsavedEditsToTheDeadline() {
        vaultLock.hasUnsavedEdits = true
        vaultLock.onScreenOff()
        assertEquals(VaultLock.State.UNLOCKED, vaultLock.state.value)

        vaultLock.hasUnsavedEdits = false
        vaultLock.onScreenOff()
        assertEquals(VaultLock.State.LOCKED, vaultLock.state.value)
    }
}
