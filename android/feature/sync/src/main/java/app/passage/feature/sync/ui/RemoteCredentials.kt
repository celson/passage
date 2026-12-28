package app.passage.feature.sync.ui

import app.passage.core.git.model.GitAuth
import app.passage.core.git.sync.RemoteUrls
import app.passage.core.security.HttpsCredentialStore
import app.passage.core.security.HttpsCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Credentials of the clone's HTTPS remote. Needs the vault unlocked. */
class RemoteCredentials(private val store: HttpsCredentialStore, private val vaultDir: File) {

    private val mutex = Mutex()

    /** Encrypts a token that an earlier version left in the clone's git files. */
    suspend fun migrate() = locked { extract() }

    /** Null when the remote needs none, or uses SSH. */
    suspend fun load(): GitAuth.HttpToken? = locked {
        extract()
        store.load()?.let { GitAuth.HttpToken(it.username, it.password) }
    }

    suspend fun replace(credentials: GitAuth.HttpToken?) = locked {
        if (credentials == null) store.clear() else save(credentials)
    }

    suspend fun isHttpsRemote(): Boolean = locked { RemoteUrls.isHttps(RemoteUrls.origin(vaultDir)) }

    private fun extract() = RemoteUrls.extractCredentials(vaultDir, ::save)

    private fun save(credentials: GitAuth.HttpToken) =
        store.save(HttpsCredentials(credentials.username, credentials.token))

    private suspend fun <T> locked(block: () -> T): T =
        withContext(Dispatchers.IO) { mutex.withLock { block() } }
}
