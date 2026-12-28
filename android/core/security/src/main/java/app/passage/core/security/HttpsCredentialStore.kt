package app.passage.core.security

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

class HttpsCredentials(val username: String, val password: String)

/**
 * Keeps the username and token of an HTTPS remote encrypted at rest under [VaultLock]. [load] and
 * [save] throw [VaultLockedException] while the vault is locked.
 */
class HttpsCredentialStore(keysDir: File, private val vaultLock: VaultLock) {

    private val file = File(keysDir, "https_credentials.enc")

    fun load(): HttpsCredentials? = vaultLock.readEncrypted(file)?.let { content ->
        DataInputStream(ByteArrayInputStream(content)).use { HttpsCredentials(it.readUTF(), it.readUTF()) }
    }

    fun save(credentials: HttpsCredentials) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeUTF(credentials.username)
            it.writeUTF(credentials.password)
        }
        vaultLock.writeEncrypted(file, bytes.toByteArray())
    }

    fun clear() {
        file.delete()
    }
}
