package app.passage.core.git.sync

import app.passage.core.git.model.ConflictStrategy
import app.passage.core.git.model.GitAuth
import app.passage.core.git.model.GitException
import app.passage.core.git.model.GitRepoStatus
import app.passage.core.git.model.SyncResult
import app.passage.core.git.ssh.CustomSshSessionFactory
import app.passage.core.git.ssh.PinnedHostKeyStore
import app.passage.core.git.ssh.PinningHostKeyRepository
import app.passage.core.git.tree.VaultFiles
import app.passage.core.git.tree.VaultPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.CheckoutCommand
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.MergeCommand
import org.eclipse.jgit.api.MergeResult
import org.eclipse.jgit.api.PullResult
import org.eclipse.jgit.api.TransportConfigCallback
import org.eclipse.jgit.api.errors.CheckoutConflictException
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.BranchTrackingStatus
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.RepositoryState
import org.eclipse.jgit.merge.ResolveMerger
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.Transport
import java.io.File

class GitSyncEngine(private val hostKeyStore: PinnedHostKeyStore) {

    /**
     * Clones a remote git repository into [destinationDir].
     */
    suspend fun clone(
        remoteUrl: String,
        destinationDir: File,
        auth: GitAuth,
        onProgress: ((task: String, percent: Float) -> Unit)? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var hostKeys: PinningHostKeyRepository? = null
        runCatching {
            if (destinationDir.exists() && destinationDir.list()?.isNotEmpty() == true) {
                throw GitException.OperationFailed("Destination directory is not empty: ${destinationDir.absolutePath}")
            }

            // It would end up unencrypted in .git/config
            require(RemoteUrls.split(remoteUrl).credentials == null) { "Credentials must not be part of the URL" }

            val cloneCommand = Git.cloneRepository()
                .setURI(remoteUrl)
                .setDirectory(destinationDir)
                .setProgressMonitor(createProgressMonitor(onProgress))

            hostKeys = configureAuthentication(cloneCommand, auth, remoteUrl)
            val git = cloneCommand.call()
            git.close()
        }.recoverCatching { error -> throw hostKeyFailure(hostKeys) ?: error }
    }

    /**
     * Performs a Pull (fetch + merge fast-forward) from the remote tracking branch.
     */
    suspend fun pull(
        repoDir: File,
        auth: GitAuth
    ): SyncResult = withContext(Dispatchers.IO) {
        var hostKeys: PinningHostKeyRepository? = null
        try {
            Git.open(repoDir).use { git ->
                // A merge left unfinished (by an older version, for instance) blocks any pull
                when (git.repository.repositoryState) {
                    RepositoryState.MERGING_RESOLVED -> concludeMerge(git, DEFAULT_AUTHOR_NAME, DEFAULT_AUTHOR_EMAIL)
                    RepositoryState.MERGING -> return@withContext SyncResult.HasConflicts(conflictedFiles(git))
                    else -> Unit
                }

                fun pullOnce(): PullResult {
                    val pullCmd = git.pull()
                        .setFastForward(MergeCommand.FastForwardMode.FF)
                    hostKeys = configureAuthentication(pullCmd, auth, RemoteUrls.origin(git.repository.config))
                    return pullCmd.call()
                }

                // Git refuses to update a file that has uncommitted changes. Committing them turns
                // that into a merge, whose conflicts the user can resolve
                var pullResult = try {
                    pullOnce()
                } catch (e: CheckoutConflictException) {
                    null
                }
                if (pullResult == null || pullResult.isBlockedByLocalChanges()) {
                    commitChanges(git, "Local changes from Passage Android", DEFAULT_AUTHOR_NAME, DEFAULT_AUTHOR_EMAIL)
                    pullResult = pullOnce()
                }

                if (pullResult.isSuccessful) {
                    val mergeResult = pullResult.mergeResult
                    val commitId = mergeResult?.newHead?.name
                    SyncResult.Success(commitId, "Repository updated successfully")
                } else {
                    val conflicts = pullResult.mergeResult?.conflicts?.keys?.toList() ?: emptyList()
                    if (conflicts.isNotEmpty()) {
                        SyncResult.HasConflicts(conflicts)
                    } else {
                        SyncResult.Failure(
                            GitException.OperationFailed(
                                "Pull failed with status: ${pullResult.mergeResult?.mergeStatus}"
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            SyncResult.Failure(hostKeyFailure(hostKeys) ?: mapException(e))
        }
    }

    /**
     * Stages changes, creates a commit, and pushes to remote repository.
     */
    suspend fun commitAndPush(
        repoDir: File,
        message: String,
        authorName: String = "Passage Android",
        authorEmail: String = "passage@local",
        auth: GitAuth,
        filesToStage: List<String>? = null
    ): SyncResult = withContext(Dispatchers.IO) {
        var hostKeys: PinningHostKeyRepository? = null
        try {
            Git.open(repoDir).use { git ->
                val repo = git.repository

                // Staging would silently "resolve" files that still hold unresolved conflicts
                if (repo.repositoryState == RepositoryState.MERGING) {
                    val conflicts = conflictedFiles(git)
                    if (conflicts.isNotEmpty()) return@withContext SyncResult.HasConflicts(conflicts)
                }

                val commit = commitChanges(git, message, authorName, authorEmail, filesToStage)

                val ahead = BranchTrackingStatus.of(repo, repo.branch)?.aheadCount ?: 0
                if (commit == null && ahead == 0) {
                    return@withContext SyncResult.Success(
                        repo.resolve(Constants.HEAD)?.name,
                        "Nothing to push: already up to date"
                    )
                }

                val pushCmd = git.push()
                hostKeys = configureAuthentication(pushCmd, auth, RemoteUrls.origin(repo.config))
                val pushResults = pushCmd.call()

                val pushSuccess = pushResults.all { result ->
                    result.remoteUpdates.all {
                        it.status == org.eclipse.jgit.transport.RemoteRefUpdate.Status.OK ||
                                it.status == org.eclipse.jgit.transport.RemoteRefUpdate.Status.UP_TO_DATE
                    }
                }

                if (pushSuccess) {
                    if (commit != null) {
                        SyncResult.Success(commit.name, "Committed and pushed: ${commit.shortMessage}")
                    } else {
                        SyncResult.Success(repo.resolve(Constants.HEAD)?.name, "Pushed $ahead commit(s)")
                    }
                } else {
                    val errDetails = pushResults.flatMap { it.remoteUpdates }
                        .map { "${it.remoteName}: ${it.status} (${it.message ?: "no message"})" }
                        .joinToString("; ")
                    SyncResult.Failure(GitException.OperationFailed("Push rejected: $errDetails"))
                }
            }
        } catch (e: Exception) {
            SyncResult.Failure(hostKeyFailure(hostKeys) ?: mapException(e))
        }
    }

    /**
     * Stages and commits everything. Returns null when there is nothing to record: a resolved merge
     * always needs its commit, but a clean tree must not produce an empty one.
     */
    private fun commitChanges(
        git: Git,
        message: String,
        authorName: String,
        authorEmail: String,
        filesToStage: List<String>? = null
    ): RevCommit? {
        val repo = git.repository
        excludeTemporaryFiles(repo.directory)
        val addCmd = git.add()
        if (filesToStage.isNullOrEmpty()) {
            addCmd.addFilepattern(".")
        } else {
            filesToStage.forEach { addCmd.addFilepattern(it) }
        }
        addCmd.call()

        // Also stage deleted files
        git.add().setUpdate(true).addFilepattern(".").call()

        val concludesMerge = repo.repositoryState == RepositoryState.MERGING_RESOLVED
        if (!git.status().call().hasUncommittedChanges() && !concludesMerge) return null
        return git.commit()
            .setMessage(message)
            .setAuthor(authorName, authorEmail)
            .call()
    }

    private fun PullResult.isBlockedByLocalChanges(): Boolean =
        mergeResult?.mergeStatus == MergeResult.MergeStatus.CHECKOUT_CONFLICT ||
            mergeResult?.failingPaths.orEmpty().values.any {
                it == ResolveMerger.MergeFailureReason.DIRTY_WORKTREE ||
                    it == ResolveMerger.MergeFailureReason.DIRTY_INDEX
            }

    /**
     * Resolves a binary merge conflict on an encrypted .age secret file.
     */
    suspend fun resolveConflict(
        repoDir: File,
        relativePath: String,
        strategy: ConflictStrategy
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            Git.open(repoDir).use { git ->
                when (strategy) {
                    ConflictStrategy.THEIRS -> takeSide(git, relativePath, CheckoutCommand.Stage.THEIRS)
                    ConflictStrategy.OURS -> takeSide(git, relativePath, CheckoutCommand.Stage.OURS)
                    ConflictStrategy.KEEP_BOTH -> keepBoth(git, repoDir, relativePath)
                }

                // Last conflict resolved: record the merge, otherwise the repository stays in
                // MERGING_RESOLVED and refuses to pull
                if (git.repository.repositoryState == RepositoryState.MERGING_RESOLVED) {
                    concludeMerge(git, DEFAULT_AUTHOR_NAME, DEFAULT_AUTHOR_EMAIL)
                }
            }
            Unit
        }
    }

    /**
     * Retrieves the repository status (uncommitted files, ahead/behind counts).
     */
    suspend fun getStatus(repoDir: File): Result<GitRepoStatus> = withContext(Dispatchers.IO) {
        runCatching {
            Git.open(repoDir).use { git ->
                val repo = git.repository
                val status = git.status().call()
                val branch = repo.branch ?: "unknown"

                val trackingStatus = BranchTrackingStatus.of(repo, branch)
                val ahead = trackingStatus?.aheadCount ?: 0
                val behind = trackingStatus?.behindCount ?: 0

                val uncommitted = mutableListOf<String>()
                uncommitted.addAll(status.uncommittedChanges)
                uncommitted.addAll(status.untracked)

                GitRepoStatus(
                    isClean = status.isClean,
                    hasUncommittedChanges = status.hasUncommittedChanges(),
                    uncommittedFiles = uncommitted.distinct(),
                    conflictedFiles = status.conflicting.sorted(),
                    aheadCount = ahead,
                    behindCount = behind,
                    currentBranch = branch
                )
            }
        }
    }

    /** Repository paths with an unresolved merge conflict; empty when [repoDir] is not a clone. */
    suspend fun conflictedPaths(repoDir: File): Set<String> = withContext(Dispatchers.IO) {
        if (!File(repoDir, Constants.DOT_GIT).exists()) return@withContext emptySet()
        Git.open(repoDir).use { git ->
            val cache = git.repository.readDirCache()
            (0 until cache.entryCount).map(cache::getEntry)
                .filter { it.stage != DirCacheEntry.STAGE_0 }
                .mapTo(mutableSetOf()) { it.pathString }
        }
    }

    /** Blobs of a conflicted file by index stage; a side that deleted the file has no stage. */
    private fun conflictStages(git: Git, relativePath: String): Map<Int, ObjectId> {
        val cache = git.repository.readDirCache()
        val stages = (0 until cache.entryCount).map(cache::getEntry)
            .filter { it.pathString == relativePath && it.stage != DirCacheEntry.STAGE_0 }
            .associate { it.stage to it.objectId }
        check(stages.isNotEmpty()) { "Não há conflito pendente em $relativePath" }
        return stages
    }

    /** Resolves the conflict with one side's version, which may be the deletion of the file. */
    private fun takeSide(git: Git, relativePath: String, side: CheckoutCommand.Stage) {
        val stage = if (side == CheckoutCommand.Stage.OURS) DirCacheEntry.STAGE_2 else DirCacheEntry.STAGE_3
        if (stage in conflictStages(git, relativePath)) {
            git.checkout().setStage(side).addPath(relativePath).call()
            git.add().addFilepattern(relativePath).call()
        } else {
            // Checking out a missing stage does nothing and would silently keep the other side
            git.rm().addFilepattern(relativePath).call()
        }
    }

    /**
     * Keeps the remote version as the secret and the local one as a `.conflict.age` copy. Both
     * come from the index: the working tree file may hold `<<<<<<<` markers, since git treats a
     * small age file without NUL bytes as text.
     */
    private fun keepBoth(git: Git, repoDir: File, relativePath: String) {
        require(relativePath.endsWith(".age")) { "\"Manter Ambos\" só se aplica a arquivos .age" }
        val repo = git.repository
        val stages = conflictStages(git, relativePath)
        val ours = stages[DirCacheEntry.STAGE_2]?.let { repo.open(it).bytes }
        val hasTheirs = DirCacheEntry.STAGE_3 in stages

        val added = mutableListOf(relativePath)
        if (hasTheirs) {
            // Save the local version before the checkout replaces the file; if it was deleted
            // locally there is nothing else to keep
            if (ours != null) added += writeConflictCopy(repoDir, relativePath, ours)
            git.checkout()
                .setStage(CheckoutCommand.Stage.THEIRS)
                .addPath(relativePath)
                .call()
        } else if (ours != null) {
            // Deleted remotely: the local version is the only one left
            VaultFiles.writeAtomically(VaultPaths.resolve(repoDir, relativePath), ours, replace = true)
        }
        added.forEach { git.add().addFilepattern(it).call() }
    }

    /** Writes [content] to the first free `.conflict.age` name and returns its repository path. */
    private fun writeConflictCopy(repoDir: File, relativePath: String, content: ByteArray): String {
        val base = relativePath.removeSuffix(".age")
        val path = generateSequence(1) { it + 1 }
            .map { if (it == 1) "$base.conflict.age" else "$base.conflict-$it.age" }
            .first { !File(repoDir, it).exists() }
        VaultFiles.writeAtomically(VaultPaths.resolve(repoDir, path), content, replace = false)
        return path
    }

    /** A write interrupted by a killed process leaves its temporary file behind: never commit it. */
    private fun excludeTemporaryFiles(gitDir: File) {
        val exclude = File(gitDir, "info/exclude")
        val pattern = "${VaultFiles.TEMP_PREFIX}*${VaultFiles.TEMP_SUFFIX}"
        val current = if (exclude.isFile) exclude.readText() else ""
        if (current.lineSequence().any { it == pattern }) return
        exclude.parentFile?.mkdirs()
        val separator = if (current.isEmpty() || current.endsWith("\n")) "" else "\n"
        exclude.appendText("$separator$pattern\n")
    }

    private fun concludeMerge(git: Git, authorName: String, authorEmail: String) {
        git.commit()
            .setMessage("Merge remote changes (resolved in Passage)")
            .setAuthor(authorName, authorEmail)
            .call()
    }

    private fun conflictedFiles(git: Git): List<String> = git.status().call().conflicting.toList()

    private companion object {
        const val DEFAULT_AUTHOR_NAME = "Passage Android"
        const val DEFAULT_AUTHOR_EMAIL = "passage@local"
    }

    // Helper: configure Transport and Credentials for any JGit command.
    // Returns the host key check used by SSH connections, which records the key it refused.
    private fun <C : org.eclipse.jgit.api.TransportCommand<C, *>> configureAuthentication(
        command: C,
        auth: GitAuth,
        remoteUrl: String?
    ): PinningHostKeyRepository? {
        fun useSshKey(privateKeyContent: String, passphrase: String?): PinningHostKeyRepository {
            val hostKeys = PinningHostKeyRepository(hostKeyStore)
            val sessionFactory = CustomSshSessionFactory(
                privateKeyContent = privateKeyContent,
                passphrase = passphrase,
                hostKeys = hostKeys
            )
            command.setTransportConfigCallback(TransportConfigCallback { transport ->
                if (transport is SshTransport) {
                    transport.sshSessionFactory = sessionFactory
                }
            })
            return hostKeys
        }

        return when (auth) {
            is GitAuth.SshKey -> useSshKey(auth.privateKeyContent, auth.passphrase)

            is GitAuth.SshKeyFile -> useSshKey(auth.keyFile.readText(Charsets.UTF_8), auth.passphrase)

            is GitAuth.HttpToken -> {
                remoteUrl?.let { command.setCredentialsProvider(RemoteCredentialsProvider(it, auth)) }
                null
            }

            is GitAuth.None -> null // Anonymous access
        }
    }

    private fun hostKeyFailure(hostKeys: PinningHostKeyRepository?): GitException? =
        hostKeys?.rejected?.let { rejected ->
            if (rejected.changed) GitException.HostKeyChanged(rejected.key) else GitException.UnknownHostKey(rejected.key)
        }

    private fun createProgressMonitor(callback: ((String, Float) -> Unit)?): ProgressMonitor {
        return object : ProgressMonitor {
            private var currentTask = ""
            private var totalWork = 0
            private var completedWork = 0

            override fun start(totalTasks: Int) {}

            override fun beginTask(title: String, totalWork: Int) {
                this.currentTask = title
                this.totalWork = totalWork
                this.completedWork = 0
                callback?.invoke(currentTask, 0f)
            }

            override fun update(completed: Int) {
                this.completedWork += completed
                val progress = if (totalWork > 0) completedWork.toFloat() / totalWork else 0f
                callback?.invoke(currentTask, progress)
            }

            override fun endTask() {
                callback?.invoke(currentTask, 1f)
            }

            override fun isCancelled(): Boolean = false
            override fun showDuration(enabled: Boolean) {}
        }
    }

    private fun mapException(e: Exception): GitException {
        val msg = e.message ?: "Unknown git error"
        return when {
            msg.contains("Auth fail", ignoreCase = true) || msg.contains("not authorized", ignoreCase = true) ->
                GitException.AuthenticationFailed("Git authentication failed: check credentials/keys", e)

            msg.contains("Connection refused", ignoreCase = true) || msg.contains("UnknownHostException", ignoreCase = true) ->
                GitException.NetworkError("Network error: unable to connect to remote host", e)

            else -> GitException.OperationFailed(msg, e)
        }
    }
}
