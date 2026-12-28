package app.passage.core.git.sync

import app.passage.core.git.model.GitAuth
import app.passage.core.git.model.SyncResult
import app.passage.core.git.ssh.PinnedHostKeyStore
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.transport.CredentialItem
import org.eclipse.jgit.transport.URIish
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import kotlin.concurrent.thread

class HttpsCredentialsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val auth = GitAuth.HttpToken("ana", TOKEN)
    private lateinit var origin: Git
    private lateinit var server: GitFileServer
    private lateinit var engine: GitSyncEngine
    private val vault get() = File(tmp.root, "vault")

    @Before
    fun setUp() {
        origin = Git.init().setDirectory(tmp.newFolder("origin")).setInitialBranch("main").call()
        commit(origin, "a.age")
        server = GitFileServer(origin, "ana:$TOKEN")
        engine = GitSyncEngine(PinnedHostKeyStore(File(tmp.root, "known_hosts")))
    }

    @After
    fun tearDown() {
        server.close()
        origin.close()
    }

    private fun commit(git: Git, name: String) {
        File(git.repository.workTree, name).writeText(name)
        git.add().addFilepattern(name).call()
        git.commit().setSign(false).setMessage(name).setAuthor("t", "t@local").setCommitter("t", "t@local").call()
    }

    private fun filesWithToken() = File(vault, ".git").walkTopDown()
        .filter { it.isFile && TOKEN in it.readText(Charsets.ISO_8859_1) }
        .map { it.name }.toList()

    @Test
    fun splitsCredentialsFromTheUrl() {
        fun check(url: String, clean: String, username: String?, token: String?) {
            val remote = RemoteUrls.split(url)
            assertEquals(clean, remote.url)
            assertEquals(username, remote.credentials?.username)
            assertEquals(token, remote.credentials?.token)
        }
        check("https://ana:t0k@host/r.git", "https://host/r.git", "ana", "t0k")
        check("HTTPS://t0k@host:8443/r%20s", "HTTPS://host:8443/r%20s", "t0k", "")
        check("https://ana:a%40b+c@host/r", "https://host/r", "ana", "a@b+c")
        check("https://ana:a@b%@host/r", "https://host/r", "ana", "a@b%")
        check("https://host/r@v2", "https://host/r@v2", null, null)
        check("ssh://git@host/r.git", "ssh://git@host/r.git", null, null)
        check("git@host:r.git", "git@host:r.git", null, null)
    }

    @Test
    fun clonesAndMergesWithoutWritingTheToken() = runBlocking {
        engine.clone(server.url, vault, auth).getOrThrow()
        Git.open(vault).use { git ->
            git.repository.config.apply { setBoolean("commit", null, "gpgsign", false); save() }
            commit(git, "local.age")
            commit(origin, "remote.age")

            val result = engine.pull(vault, auth)
            assertTrue("$result", result is SyncResult.Success)

            val head = git.log().setMaxCount(1).call().single()
            assertEquals("the pull had to merge", 2, head.parentCount)
            assertFalse(TOKEN in head.fullMessage)
        }
        assertEquals(emptyList<String>(), filesWithToken())
    }

    @Test
    fun aWrongTokenFailsWithoutShowingIt() = runBlocking {
        val error = engine.clone(server.url, vault, GitAuth.HttpToken("ana", "errado")).exceptionOrNull()!!
        assertFalse(generateSequence(error) { it.cause }.any { "errado" in it.message.orEmpty() })
    }

    @Test
    fun refusesToCloneAUrlWithCredentials() = runBlocking {
        val error = engine.clone("https://ana:$TOKEN@localhost/r", vault, GitAuth.None).exceptionOrNull()!!
        assertFalse(TOKEN in error.message.orEmpty())
        assertFalse(File(vault, ".git").exists())
    }

    @Test
    fun movesTheTokenOutOfAnOldClone() = runBlocking {
        engine.clone(server.url, vault, auth).getOrThrow()
        val dirty = server.url.replace("://", "://ana:$TOKEN@")
        Git.open(vault).use { git ->
            git.repository.config.apply { setString("remote", "origin", "url", dirty); save() }
        }
        val gitDir = File(vault, ".git")
        val log = File(gitDir, "logs/HEAD").apply { appendText("merge \u00e9 of $dirty: ok\n") }
        File(gitDir, "FETCH_HEAD").writeText("branch 'main' of $dirty\n")

        // A failure to encrypt the token must not lose it
        assertTrue(runCatching { RemoteUrls.extractCredentials(vault) { error("locked") } }.isFailure)
        assertEquals(dirty, RemoteUrls.origin(vault))

        val saved = mutableListOf<GitAuth.HttpToken>()
        repeat(2) { RemoteUrls.extractCredentials(vault) { saved += it } }

        assertEquals(listOf(auth), saved)
        assertEquals(server.url, RemoteUrls.origin(vault))
        assertEquals(emptyList<String>(), filesWithToken())
        assertTrue(log.readText().endsWith("merge \u00e9 of ${server.url}: ok\n"))
        assertTrue(engine.pull(vault, saved.single()) is SyncResult.Success)
    }

    @Test
    fun ignoresADirectoryThatIsNotAClone() {
        RemoteUrls.extractCredentials(tmp.newFolder("empty")) { error("nothing to save") }
        assertNull(RemoteUrls.origin(File(tmp.root, "empty")))
    }

    @Test
    fun theTokenIsOnlyGivenToTheServerOfTheRemote() {
        val provider = RemoteCredentialsProvider("https://host/r.git", auth)
        fun answers(url: String): Boolean =
            provider.get(URIish(url), CredentialItem.Username(), CredentialItem.Password())

        assertTrue(answers("https://host/other"))
        assertTrue(answers("https://HOST:443/r.git"))
        assertFalse(answers("https://evil.example/r.git"))
        assertFalse(answers("http://host/r.git"))
        assertFalse(answers("https://host:8443/r.git"))
    }

    /** Serves a repository's files over git's "dumb" HTTP protocol, behind basic authentication. */
    private class GitFileServer(private val git: Git, credentials: String) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val expected = "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray())
        val url = "http://${socket.inetAddress.hostAddress}:${socket.localPort}/r.git"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) runCatching { socket.accept().use(::answer) }
            }
        }

        private fun answer(client: Socket) {
            val request = client.getInputStream().bufferedReader()
            val path = request.readLine().split(' ')[1].substringBefore('?').removePrefix("/r.git/")
            val headers = generateSequence { request.readLine()?.takeIf { it.isNotEmpty() } }.toList()
            val authorized = headers.any { it.equals("Authorization: $expected", ignoreCase = true) }
            val file = File(git.repository.directory, path)
            val body = when {
                path == "info/refs" -> "${git.repository.resolve("HEAD").name}\trefs/heads/main\n".toByteArray()
                file.isFile -> file.readBytes()
                else -> null
            }
            val status = when {
                !authorized -> "401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"git\""
                body == null -> "404 Not Found"
                else -> "200 OK"
            }
            val content = body.takeIf { authorized } ?: ByteArray(0)
            client.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Type: text/plain\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(content)
                flush()
            }
        }

        override fun close() = socket.close()
    }

    private companion object {
        const val TOKEN = "ghp_segredo123"
    }
}
