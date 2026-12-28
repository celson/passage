package app.passage.feature.vault.ui

import app.passage.core.domain.model.SecretDetail
import app.passage.core.domain.model.SecretItem
import app.passage.core.domain.model.VaultFolder
import app.passage.core.domain.repository.SecretRepository
import app.passage.core.domain.usecase.GetVaultTreeUseCase
import app.passage.core.security.DraftStore
import app.passage.core.security.SavedDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VaultViewModelTest {

    private object NoDrafts : DraftStore {
        override val savedDrafts = MutableStateFlow(emptyList<SavedDraft>())
        override fun refresh() = Unit
        override fun load(key: String): ByteArray? = null
        override fun save(key: String, draft: ByteArray) = Unit
        override fun delete(key: String) = Unit
        override fun setBeforeLock(action: (() -> Boolean)?) = Unit
        override fun onLockUnblocked() = Unit
    }

    private class FakeRepository(var root: VaultFolder) : SecretRepository {
        override fun getVaultTree() = flow { emit(root) }
        override suspend fun getSecretDetail(relativePath: String) = error("unused")
        override suspend fun saveSecret(
            relativePath: String,
            secret: SecretDetail,
            recipientsOverride: List<String>?,
            originalPath: String?
        ) = error("unused")
        override suspend fun deleteSecret(relativePath: String) = error("unused")
        override suspend fun searchSecrets(query: String) = error("unused")
    }

    private fun folder(path: String, vararg subfolders: VaultFolder) = VaultFolder(
        path.substringAfterLast('/'), path, subfolders.toList(), listOf(SecretItem("s", "$path/s.age", path, 0L))
    )

    @Before
    fun setMain() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMain() = Dispatchers.resetMain()

    @Test
    fun refreshShowsWhatChangedAndLeavesAFolderThatIsGone() = runTest {
        val repository = FakeRepository(folder("", folder("a", folder("a/b"))))
        val viewModel = VaultViewModel(GetVaultTreeUseCase(repository), NoDrafts)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.openFolder("a/b")

        viewModel.refresh()
        assertEquals(listOf("a", "b"), viewModel.currentPath.value)

        repository.root = folder("", folder("a"))
        viewModel.refresh()
        assertEquals(VaultUiState.Success(repository.root), viewModel.uiState.value)
        assertEquals(listOf("a"), viewModel.currentPath.value)
    }
}
