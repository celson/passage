package app.passage.core.git.sync

import app.passage.core.git.model.ConflictStrategy
import app.passage.core.git.model.GitAuth
import app.passage.core.git.model.SyncResult
import app.passage.core.git.ssh.PinnedHostKeyStore
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PullWithLocalChangesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var origin: Git
    private lateinit var vault: Git
    private lateinit var engine: GitSyncEngine

    @Before
    fun setUp() {
        origin = Git.init().setDirectory(tmp.newFolder("origin")).setInitialBranch("main").call()
        write(origin, "a.age", "base")
        write(origin, "b.age", "base")
        commit(origin)
        vault = Git.cloneRepository().setURI(origin.repository.workTree.toURI().toString())
            .setDirectory(File(tmp.root, "vault")).call()
        vault.repository.config.apply { setBoolean("commit", null, "gpgsign", false); save() }
        engine = GitSyncEngine(PinnedHostKeyStore(File(tmp.root, "known_hosts")))
    }

    @After
    fun tearDown() {
        vault.close()
        origin.close()
    }

    private fun file(git: Git, name: String) = File(git.repository.workTree, name)
    private fun write(git: Git, name: String, text: String) = file(git, name).writeText(text)

    private fun commit(git: Git) {
        git.add().addFilepattern(".").call()
        git.commit().setSign(false).setMessage("c").setAuthor("t", "t@local").setCommitter("t", "t@local").call()
    }

    private fun pull() = runBlocking { engine.pull(vault.repository.workTree, GitAuth.None) }

    private fun assertConflictKeepsBothVersions() {
        assertEquals(SyncResult.HasConflicts(listOf("a.age")), pull())
        runBlocking { engine.resolveConflict(vault.repository.workTree, "a.age", ConflictStrategy.KEEP_BOTH).getOrThrow() }
        assertEquals("remote", file(vault, "a.age").readText())
        assertEquals("local", file(vault, "a.conflict.age").readText())
    }

    @Test
    fun theSameSecretEditedOnBothSidesIsAConflict() {
        write(vault, "a.age", "local")
        write(origin, "a.age", "remote")
        commit(origin)
        assertConflictKeepsBothVersions()
    }

    @Test
    fun alsoWhenThereAreCommitsToPush() {
        write(vault, "b.age", "pushed later")
        commit(vault)
        write(vault, "a.age", "local")
        write(origin, "a.age", "remote")
        commit(origin)
        assertConflictKeepsBothVersions()
    }

    @Test
    fun aSecretCreatedOnBothSidesIsAConflict() {
        write(vault, "new.age", "local")
        write(origin, "new.age", "remote")
        commit(origin)
        assertEquals(SyncResult.HasConflicts(listOf("new.age")), pull())
    }

    @Test
    fun editsOfOtherSecretsStayUncommitted() {
        write(vault, "b.age", "local")
        write(origin, "a.age", "remote")
        commit(origin)

        assertTrue(pull() is SyncResult.Success)

        assertEquals("remote", file(vault, "a.age").readText())
        assertEquals("local", file(vault, "b.age").readText())
        assertFalse(vault.status().call().isClean)
    }
}
