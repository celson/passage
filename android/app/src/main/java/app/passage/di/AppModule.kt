package app.passage.di

import app.passage.core.database.PassageDatabase
import app.passage.core.domain.model.SecretDetail
import app.passage.core.domain.model.SecretItem
import app.passage.core.domain.model.VaultFolder
import app.passage.core.domain.repository.SecretRepository
import app.passage.core.domain.usecase.DeleteSecretUseCase
import app.passage.core.domain.usecase.GetSecretDetailUseCase
import app.passage.core.domain.usecase.GetVaultTreeUseCase
import app.passage.core.domain.usecase.SaveSecretUseCase
import app.passage.core.git.ssh.PinnedHostKeyStore
import app.passage.core.git.sync.GitSyncEngine
import app.passage.core.git.tree.GopassTreeWalker
import app.passage.core.git.tree.RecipientTrustStore
import app.passage.core.git.tree.VaultFiles
import app.passage.core.git.tree.VaultPaths
import app.passage.core.git.tree.VaultItem
import app.passage.core.security.BiometricAuthManager
import app.passage.core.security.DraftStore
import app.passage.core.security.EditorDraftStore
import app.passage.core.security.HttpsCredentialStore
import app.passage.core.security.IdentityStore
import app.passage.core.security.SecureClipboardManager
import app.passage.core.security.SshKeyStore
import app.passage.core.security.VaultLock
import app.passage.crypto.AgeCryptoManager
import app.passage.crypto.ageUserMessage
import app.passage.crypto.GopassAttribute
import app.passage.crypto.GopassSecret
import app.passage.feature.detail.ui.SecretDetailViewModel
import app.passage.feature.editor.ui.SecretEditorViewModel
import app.passage.feature.sync.ui.RemoteCredentials
import app.passage.feature.sync.ui.SyncViewModel
import app.passage.feature.vault.ui.VaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files

val appModule = module {
    // Core Managers
    single { AgeCryptoManager() }
    // Trust decisions live in app-private storage, outside the vault clone the remote controls
    single { PinnedHostKeyStore(File(get<android.content.Context>().filesDir, "trust/known_hosts")) }
    single { RecipientTrustStore(File(get<android.content.Context>().filesDir, "trust/recipients")) }
    single { GitSyncEngine(get()) }
    single { GopassTreeWalker() }
    single { VaultLock.getInstance(get()) }
    single { IdentityStore(get(), get()) }
    single<DraftStore> { EditorDraftStore(VaultLock.keysDir(get()), get()) }
    single {
        val context = get<android.content.Context>()
        SshKeyStore(context, get(), legacyPlainFile = File(context.filesDir, "ssh/id_ed25519"))
    }
    single {
        val context = get<android.content.Context>()
        RemoteCredentials(HttpsCredentialStore(VaultLock.keysDir(context), get()), File(context.filesDir, "vault"))
    }
    single { SecureClipboardManager(get()) }
    single { BiometricAuthManager(get()) }

    // Database
    single { PassageDatabase.getInstance(get()) }
    single { get<PassageDatabase>().secretDao() }

    // Repositories
    single<SecretRepository> {
        val repoDir = File(get<android.content.Context>().filesDir, "vault")
        object : SecretRepository {
            private val walker = get<GopassTreeWalker>()
            private val crypto = get<AgeCryptoManager>()
            private val identityStore = get<IdentityStore>()
            private val recipientTrust = get<RecipientTrustStore>()
            private val gitSyncEngine = get<GitSyncEngine>()
            private val drafts = get<DraftStore>()

            override fun getVaultTree(): Flow<VaultFolder> = flow {
                val rootItem = walker.buildTree(repoDir)
                emit(mapToVaultFolder(rootItem))
            }.flowOn(Dispatchers.IO)

            override suspend fun getSecretDetail(relativePath: String): Result<SecretDetail> = runCatching {
                val file = VaultPaths.resolve(repoDir, relativePath)
                val encryptedBytes = file.readBytes()
                val gopassSecret = crypto.decryptSecret(encryptedBytes, identityStore.getIdentities())
                    .getOrElse { throw IllegalStateException(it.ageUserMessage(), it) }

                SecretDetail(
                    name = file.name.removeSuffix(".age"),
                    relativePath = relativePath,
                    password = gopassSecret.password,
                    attributes = gopassSecret.attributes.map { it.key to it.value },
                    notes = gopassSecret.notes
                )
            }

            override suspend fun saveSecret(
                relativePath: String,
                secret: SecretDetail,
                recipientsOverride: List<String>?,
                originalPath: String?
            ): Result<Unit> = runCatching {
                val file = VaultPaths.resolve(repoDir, relativePath)
                val source = originalPath?.let { VaultPaths.resolve(repoDir, it) }
                // Compared and deleted as entries: a symlink must not stand for the secret it points to
                val sourceEntry = originalPath?.let { VaultPaths.resolveEntry(repoDir, it) }
                val isNewFile = sourceEntry != VaultPaths.resolveEntry(repoDir, relativePath)
                check(!isNewFile || !file.exists()) {
                    "Já existe um segredo em $relativePath. Escolha outro nome."
                }

                // Resolving a conflict takes the versions git recorded, so an edit made now would be lost
                val conflicted = gitSyncEngine.conflictedPaths(repoDir)
                check(listOfNotNull(file, source).none { it.relativeTo(repoDir.canonicalFile).path in conflicted }) {
                    "Este segredo está em conflito. Resolva o conflito em Sincronizar antes de salvar."
                }

                val recipients = recipientsOverride ?: trustedRecipientsFor(relativePath)
                val gopassSecret = GopassSecret(
                    password = secret.password,
                    attributes = secret.attributes.map { GopassAttribute(it.first, it.second) },
                    notes = secret.notes
                )
                val encrypted = if (source == null) {
                    crypto.encryptSecret(gopassSecret, recipients)
                } else {
                    crypto.updateSecret(source.readBytes(), identityStore.getIdentities(), gopassSecret, recipients)
                }.getOrElse { throw IllegalStateException(it.ageUserMessage(), it) }

                VaultFiles.writeAtomically(file, encrypted, replace = !isNewFile)

                // Rename: the old file goes only after the new one is safely on disk
                if (sourceEntry != null && isNewFile) {
                    check(sourceEntry.delete()) {
                        "O segredo foi salvo em $relativePath, mas o arquivo antigo não pôde ser removido."
                    }
                }
            }

            /** Recipients files come from the remote: only a set the user approved is used to encrypt. */
            private fun trustedRecipientsFor(relativePath: String): List<String> {
                val recipientsFile = walker.findRecipientsFileForPath(repoDir, relativePath) ?: return emptyList()
                check(recipientTrust.isTrusted(recipientsFile)) {
                    "Os destinatários em ${recipientsFile.relativePath} ainda não foram aprovados neste aparelho. " +
                        "Revise-os em Sincronizar antes de salvar."
                }
                return recipientsFile.recipients
            }

            override suspend fun deleteSecret(relativePath: String): Result<Unit> = runCatching {
                Files.deleteIfExists(VaultPaths.resolveEntry(repoDir, relativePath).toPath())
                // The draft holds the password too
                drafts.delete(DraftStore.editKey(relativePath))
            }

            override suspend fun searchSecrets(query: String): List<SecretItem> {
                return walker.listAllSecrets(repoDir)
                    .filter { it.name.contains(query, ignoreCase = true) || it.relativePath.contains(query, ignoreCase = true) }
                    .map { SecretItem(it.name, it.relativePath, it.parentFolder, it.lastModifiedMs) }
            }

            private fun mapToVaultFolder(folderItem: VaultItem.Folder): VaultFolder {
                val subfolders = folderItem.children.filterIsInstance<VaultItem.Folder>().map { mapToVaultFolder(it) }
                val secrets = folderItem.children.filterIsInstance<VaultItem.SecretFile>().map {
                    SecretItem(it.name, it.relativePath, folderItem.relativePath, it.lastModifiedMs)
                }
                return VaultFolder(folderItem.name, folderItem.relativePath, subfolders, secrets)
            }
        }
    }

    // Use Cases
    single { GetVaultTreeUseCase(get()) }
    single { GetSecretDetailUseCase(get()) }
    single { SaveSecretUseCase(get()) }
    single { DeleteSecretUseCase(get()) }

    // ViewModels
    viewModel { VaultViewModel(get(), get()) }
    viewModel { SecretDetailViewModel(get(), get(), get()) }
    viewModel { SecretEditorViewModel(get(), get(), get()) }
    viewModel {
        val context = get<android.content.Context>()
        SyncViewModel(
            gitSyncEngine = get(),
            clipboardManager = get(),
            cryptoManager = get(),
            identityStore = get(),
            sshKeyStore = get(),
            remoteCredentials = get(),
            hostKeyStore = get(),
            treeWalker = get(),
            recipientTrust = get(),
            vaultDir = File(context.filesDir, "vault")
        )
    }
}
