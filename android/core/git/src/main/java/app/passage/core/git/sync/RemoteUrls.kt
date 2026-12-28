package app.passage.core.git.sync

import app.passage.core.git.model.GitAuth
import app.passage.core.git.tree.VaultFiles
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.transport.CredentialItem
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import java.io.File
import java.net.URLDecoder

/**
 * Keeps credentials out of remote URLs. Git writes the URL unencrypted in `.git/config` and its
 * logs, and even in the message of a merge commit, which is then pushed.
 */
object RemoteUrls {

    class Remote(val url: String, val credentials: GitAuth.HttpToken?)

    // Up to the last '@' before the path: earlier versions accepted one inside the password
    private val embedded = Regex("(https?://)([^/\\s]*)@", RegexOption.IGNORE_CASE)

    /** Splits `https://user:token@host/path` into the clean URL and its credentials. */
    fun split(url: String): Remote {
        val match = embedded.matchAt(url, 0) ?: return Remote(url, null)
        val (scheme, userInfo) = match.destructured
        val credentials = GitAuth.HttpToken(
            username = decode(userInfo.substringBefore(':')),
            token = decode(userInfo.substringAfter(':', ""))
        )
        return Remote(scheme + url.substring(match.range.last + 1), credentials.takeIf { userInfo.isNotEmpty() })
    }

    /** URL of the remote of the clone in [repoDir]; null when there is none. */
    fun origin(repoDir: File): String? {
        if (!File(repoDir, Constants.DOT_GIT).exists()) return null
        return Git.open(repoDir).use { origin(it.repository.config) }
    }

    internal fun origin(config: Config): String? =
        config.getString(REMOTE, Constants.DEFAULT_REMOTE_NAME, URL)

    fun isHttps(url: String?): Boolean = url?.startsWith("https://", ignoreCase = true) == true

    /**
     * Moves credentials that earlier versions left in the clone's files to [save]. The config is
     * cleaned last, so an interrupted run starts over the next time.
     */
    fun extractCredentials(repoDir: File, save: (GitAuth.HttpToken) -> Unit) {
        if (!File(repoDir, Constants.DOT_GIT).exists()) return
        Git.open(repoDir).use { git ->
            val config = git.repository.config
            val entries = config.getSubsections(REMOTE).flatMap { name ->
                listOf(URL, PUSH_URL).map { key -> Triple(name, key, config.getStringList(REMOTE, name, key).map(::split)) }
            }.filter { (_, _, remotes) -> remotes.any { it.credentials != null } }
            if (entries.isEmpty()) return

            val ofOrigin = origin(config)?.let { split(it).credentials }
            save(ofOrigin ?: entries.firstNotNullOf { (_, _, remotes) -> remotes.firstNotNullOfOrNull { it.credentials } })

            cleanRecords(git.repository.directory)
            entries.forEach { (name, key, remotes) -> config.setStringList(REMOTE, name, key, remotes.map { it.url }) }
            config.save()
        }
    }

    private fun cleanRecords(gitDir: File) {
        val logs = File(gitDir, "logs").walkTopDown().filter { it.isFile }
        val messages = listOf("FETCH_HEAD", "MERGE_MSG", "COMMIT_EDITMSG").map { File(gitDir, it) }.filter { it.isFile }
        (logs + messages).forEach { file ->
            // Latin-1 maps every byte to itself, whatever the encoding of the file
            val text = file.readText(Charsets.ISO_8859_1)
            val clean = embedded.replace(text) { it.groupValues[1] }
            if (clean != text) VaultFiles.writeAtomically(file, clean.toByteArray(Charsets.ISO_8859_1), replace = true)
        }
    }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    private const val REMOTE = "remote"
    private const val URL = "url"
    private const val PUSH_URL = "pushurl"
}

/** Answers only the server of [remoteUrl], so a redirect cannot send the token to another one. */
internal class RemoteCredentialsProvider(remoteUrl: String, auth: GitAuth.HttpToken) :
    UsernamePasswordCredentialsProvider(auth.username, auth.token) {

    private val server = serverOf(URIish(remoteUrl))

    override fun get(uri: URIish, vararg items: CredentialItem): Boolean =
        serverOf(uri) == server && super.get(uri, *items)

    private fun serverOf(uri: URIish): Triple<String?, String?, Int> {
        val scheme = uri.scheme?.lowercase()
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        return Triple(scheme, uri.host?.lowercase(), port)
    }
}
