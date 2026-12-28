package app.passage.core.git.sync

import app.passage.core.git.model.ConflictStrategy
import app.passage.core.git.ssh.PinnedHostKeyStore
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.MergeResult
import org.eclipse.jgit.lib.RepositoryState
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ResolveConflictTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var repoDir: File
    private lateinit var git: Git
    private lateinit var engine: GitSyncEngine

    // NUL-free, like a small age file: git merges it as text and writes conflict markers
    private val base = "age-encryption.org/v1\nbase\n".toByteArray()
    private val ours = "age-encryption.org/v1\nours \u00e9\n".toByteArray()
    private val theirs = "age-encryption.org/v1\ntheirs\n".toByteArray()

    @Before
    fun setUp() {
        repoDir = tmp.newFolder("vault")
        git = Git.init().setDirectory(repoDir).setInitialBranch("main").call()
        git.repository.config.apply {
            setBoolean("commit", null, "gpgsign", false)
            setBoolean("core", null, "autocrlf", false)
            save()
        }
        engine = GitSyncEngine(PinnedHostKeyStore(File(tmp.root, "known_hosts")))
    }

    @After
    fun tearDown() = git.close()

    private val secret get() = File(repoDir, "web/a.age")

    private fun commit(content: ByteArray?) {
        if (content == null) {
            git.rm().addFilepattern("web/a.age").call()
        } else {
            secret.parentFile!!.mkdirs()
            secret.writeBytes(content)
            git.add().addFilepattern("web/a.age").call()
        }
        git.commit().setMessage("change").setAuthor("t", "t@local").setCommitter("t", "t@local").call()
    }

    /** Commits [local] on main and [remote] on another branch, then merges them. */
    private fun conflict(local: ByteArray?, remote: ByteArray?) {
        commit(base)
        git.checkout().setCreateBranch(true).setName("remote").call()
        commit(remote)
        git.checkout().setName("main").call()
        commit(local)
        val result = git.merge().include(git.repository.resolve("remote")).call()
        assertEquals(MergeResult.MergeStatus.CONFLICTING, result.mergeStatus)
    }

    private fun resolve(strategy: ConflictStrategy) = runBlocking {
        engine.resolveConflict(repoDir, "web/a.age", strategy).getOrThrow()
    }

    private fun assertMergeConcluded() {
        assertEquals(RepositoryState.SAFE, git.repository.repositoryState)
        assertTrue(git.status().call().isClean)
    }

    @Test
    fun keepBothCopiesOursByteForByte() {
        conflict(local = ours, remote = theirs)
        assertTrue(secret.readText().contains("<<<<<<<"))

        resolve(ConflictStrategy.KEEP_BOTH)

        assertArrayEquals(theirs, secret.readBytes())
        assertArrayEquals(ours, File(repoDir, "web/a.conflict.age").readBytes())
        assertMergeConcluded()
    }

    @Test
    fun keepBothDoesNotOverwriteAnEarlierCopy() {
        val earlier = File(repoDir, "web/a.conflict.age")
        earlier.parentFile!!.mkdirs()
        earlier.writeText("earlier")
        git.add().addFilepattern("web/a.conflict.age").call()
        conflict(local = ours, remote = theirs)

        resolve(ConflictStrategy.KEEP_BOTH)

        assertEquals("earlier", earlier.readText())
        assertArrayEquals(ours, File(repoDir, "web/a.conflict-2.age").readBytes())
        assertMergeConcluded()
    }

    @Test
    fun keepBothKeepsOursWhenDeletedRemotely() {
        conflict(local = ours, remote = null)

        resolve(ConflictStrategy.KEEP_BOTH)

        assertArrayEquals(ours, secret.readBytes())
        assertMergeConcluded()
    }

    @Test
    fun keepBothKeepsTheirsWhenDeletedLocally() {
        conflict(local = null, remote = theirs)

        resolve(ConflictStrategy.KEEP_BOTH)

        assertArrayEquals(theirs, secret.readBytes())
        assertFalse(File(repoDir, "web/a.conflict.age").exists())
        assertMergeConcluded()
    }

    @Test
    fun acceptRemoteDeletesTheFileDeletedRemotely() {
        conflict(local = ours, remote = null)

        resolve(ConflictStrategy.THEIRS)

        assertFalse(secret.exists())
        assertMergeConcluded()
    }

    @Test
    fun keepLocalDeletesTheFileDeletedLocally() {
        conflict(local = null, remote = theirs)

        resolve(ConflictStrategy.OURS)

        assertFalse(secret.exists())
        assertMergeConcluded()
    }

    @Test
    fun acceptRemoteTakesTheirsWhenDeletedLocally() {
        conflict(local = null, remote = theirs)

        resolve(ConflictStrategy.THEIRS)

        assertArrayEquals(theirs, secret.readBytes())
        assertMergeConcluded()
    }

    @Test
    fun keepLocalTakesOursWhenDeletedRemotely() {
        conflict(local = ours, remote = null)

        resolve(ConflictStrategy.OURS)

        assertArrayEquals(ours, secret.readBytes())
        assertMergeConcluded()
    }

    @Test
    fun keepLocalTakesOursWhenBothChanged() {
        conflict(local = ours, remote = theirs)

        resolve(ConflictStrategy.OURS)

        assertArrayEquals(ours, secret.readBytes())
        assertMergeConcluded()
    }

    @Test
    fun statusListsAConflictUntilItIsResolved() {
        conflict(local = ours, remote = theirs)
        assertEquals(listOf("web/a.age"), conflictedFiles())

        resolve(ConflictStrategy.OURS)

        assertEquals(emptyList<String>(), conflictedFiles())
    }

    @Test
    fun conflictedPathsCoverEditAndDeleteConflictsUntilResolved() {
        conflict(local = null, remote = theirs)
        assertEquals(setOf("web/a.age"), runBlocking { engine.conflictedPaths(repoDir) })

        resolve(ConflictStrategy.THEIRS)

        assertEquals(emptySet<String>(), runBlocking { engine.conflictedPaths(repoDir) })
    }

    @Test
    fun aFolderThatIsNotACloneHasNoConflicts() {
        assertEquals(emptySet<String>(), runBlocking { engine.conflictedPaths(tmp.newFolder("plain")) })
    }

    private fun conflictedFiles() = runBlocking { engine.getStatus(repoDir).getOrThrow().conflictedFiles }

    @Test
    fun resolvingAFileWithoutConflictFailsAndKeepsIt() {
        commit(base)

        val result = runBlocking { engine.resolveConflict(repoDir, "web/a.age", ConflictStrategy.THEIRS) }

        assertTrue(result.isFailure)
        assertArrayEquals(base, secret.readBytes())
    }
}
