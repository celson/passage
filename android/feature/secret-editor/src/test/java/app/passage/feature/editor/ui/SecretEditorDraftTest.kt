package app.passage.feature.editor.ui

import app.passage.core.domain.model.SecretDetail
import app.passage.core.domain.model.SecretItem
import app.passage.core.domain.model.VaultFolder
import app.passage.core.domain.repository.SecretRepository
import app.passage.core.domain.usecase.GetSecretDetailUseCase
import app.passage.core.domain.usecase.SaveSecretUseCase
import app.passage.core.security.DraftStore
import app.passage.core.security.SavedDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.FileNotFoundException

@OptIn(ExperimentalCoroutinesApi::class)
class SecretEditorDraftTest {

    private class FakeDrafts : DraftStore {
        val stored = mutableMapOf<String, ByteArray>()
        var onLock: (() -> Boolean)? = null
        var full = false
        var unblocked = 0
        override val savedDrafts = MutableStateFlow(emptyList<SavedDraft>())
        override fun refresh() = Unit

        override fun load(key: String) = stored[key]
        override fun save(key: String, draft: ByteArray) {
            check(!full) { "disk full" }
            stored[key] = draft
        }
        override fun delete(key: String) { stored.remove(key) }
        override fun setBeforeLock(action: (() -> Boolean)?) { onLock = action }
        override fun onLockUnblocked() { unblocked++ }
    }

    private class FakeRepository : SecretRepository {
        var secret = SecretDetail("site", "web/site", "antiga", listOf("login" to "ana"), "nota")
        var loadFailure: Exception? = null
        var saveFailure: Exception? = null
        var savedPath: String? = null
        var savedFrom: String? = null

        override fun getVaultTree(): Flow<VaultFolder> = emptyFlow()
        override suspend fun getSecretDetail(relativePath: String) =
            loadFailure?.let { Result.failure(it) } ?: Result.success(secret)

        override suspend fun saveSecret(
            relativePath: String,
            secret: SecretDetail,
            recipientsOverride: List<String>?,
            originalPath: String?
        ): Result<Unit> {
            savedPath = relativePath
            savedFrom = originalPath
            return saveFailure?.let { Result.failure(it) } ?: Result.success(Unit)
        }

        override suspend fun deleteSecret(relativePath: String) = Result.success(Unit)
        override suspend fun searchSecrets(query: String) = emptyList<SecretItem>()
    }

    private val dispatcher = StandardTestDispatcher()
    private val drafts = FakeDrafts()
    private val repository = FakeRepository()

    @Before
    fun setMain() = Dispatchers.setMain(dispatcher)

    @After
    fun resetMain() = Dispatchers.resetMain()

    private fun settle() = dispatcher.scheduler.advanceUntilIdle()

    private fun open(path: String? = "web/site", folder: String = ""): SecretEditorViewModel {
        val viewModel =
            SecretEditorViewModel(SaveSecretUseCase(repository), GetSecretDetailUseCase(repository), drafts)
        viewModel.initialize(folder, path)
        settle()
        return viewModel
    }

    @Test
    fun offersTheEditsMadeBeforeLocking() {
        val first = open()
        first.onPasswordChanged("nova")
        first.updateAttribute(0, "login", "bia")
        // No time for the delayed write: the lock itself has to store them
        drafts.onLock!!.invoke()

        val second = open()
        assertEquals("antiga", second.password.value)
        assertFalse(second.pendingDraft.value!!.secretChanged)

        second.restoreDraft()
        assertEquals("nova", second.password.value)
        assertEquals(listOf("login" to "bia"), second.attributes.value)
        assertNull(second.pendingDraft.value)
    }

    @Test
    fun onlyASecretWithoutPasswordMayStayWithoutOne() {
        assertFalse(open().isPasswordOptional)
        assertFalse(open(path = null).isPasswordOptional)

        repository.secret = repository.secret.copy(password = "")
        assertTrue(open().isPasswordOptional)
    }

    @Test
    fun storesEditsWithoutWaitingForTheLock() {
        open().notes.value = "outra nota"
        settle()
        assertEquals(1, drafts.stored.size)
    }

    @Test
    fun anUntouchedFormLeavesNoDraft() {
        open()
        drafts.onLock!!.invoke()
        assertTrue(drafts.stored.isEmpty())
    }

    @Test
    fun undoingTheEditsRemovesTheDraft() {
        val viewModel = open()
        viewModel.onPasswordChanged("nova")
        settle()
        viewModel.onPasswordChanged("antiga")
        settle()
        assertTrue(drafts.stored.isEmpty())
    }

    @Test
    fun lockingWhileTheChoiceIsPendingKeepsTheDraft() {
        open().onPasswordChanged("nova")
        settle()
        open()
        drafts.onLock!!.invoke()
        assertNotNull(open().pendingDraft.value)
    }

    @Test
    fun warnsWhenTheSecretChangedMeanwhile() {
        open().onPasswordChanged("nova")
        settle()
        repository.secret = repository.secret.copy(password = "do remoto")
        assertTrue(open().pendingDraft.value!!.secretChanged)
    }

    @Test
    fun savingRemovesTheDraftForGood() {
        val viewModel = open()
        viewModel.onPasswordChanged("nova")
        settle()
        viewModel.save()
        settle()
        drafts.onLock!!.invoke()
        assertTrue(drafts.stored.isEmpty())
    }

    @Test
    fun aFailedSaveKeepsTheDraft() {
        repository.saveFailure = IllegalStateException("conflito")
        val viewModel = open()
        viewModel.onPasswordChanged("nova")
        viewModel.save()
        settle()
        assertEquals(1, drafts.stored.size)
    }

    @Test
    fun lockingWaitsForASaveInProgress() {
        val viewModel = open()
        viewModel.onPasswordChanged("nova")
        viewModel.save()
        assertFalse(drafts.onLock!!.invoke())
        assertEquals(0, drafts.unblocked)

        settle()
        assertEquals(1, drafts.unblocked)
        assertTrue(drafts.onLock!!.invoke())
        assertTrue(drafts.stored.isEmpty())
    }

    @Test
    fun aDraftThatCannotBeStoredIsReportedAndDelaysTheLock() {
        val viewModel = open()
        drafts.full = true
        viewModel.onPasswordChanged("nova")
        settle()
        assertTrue(viewModel.draftFailed.value)
        assertFalse(drafts.onLock!!.invoke())

        drafts.full = false
        assertTrue(drafts.onLock!!.invoke())
        assertFalse(viewModel.draftFailed.value)
    }

    @Test
    fun closingRemovesTheDraftForGood() {
        val viewModel = open()
        viewModel.onPasswordChanged("nova")
        settle()
        viewModel.discardEdits()
        drafts.onLock!!.invoke()
        settle()
        assertTrue(drafts.stored.isEmpty())
    }

    @Test
    fun discardingTheOfferedDraftKeepsTheCurrentSecret() {
        open().onPasswordChanged("nova")
        settle()
        val viewModel = open()
        viewModel.discardDraft()
        settle()
        assertEquals("antiga", viewModel.password.value)
        assertTrue(drafts.stored.isEmpty())
    }

    @Test
    fun closingASecretThatDidNotOpenKeepsItsDraft() {
        open().onPasswordChanged("nova")
        settle()
        repository.loadFailure = IllegalStateException("falha")
        open().discardEdits()
        assertEquals(1, drafts.stored.size)
    }

    @Test
    fun theDraftOfAMissingSecretIsSavedAsANewOne() {
        open().onPasswordChanged("nova")
        settle()
        repository.loadFailure = FileNotFoundException("web/site.age")

        val viewModel = open()
        assertTrue(viewModel.pendingDraft.value!!.secretMissing)
        assertNull(viewModel.loadError.value)
        viewModel.restoreDraft()
        assertEquals("nova", viewModel.password.value)

        viewModel.save()
        settle()
        assertEquals("web/site.age", repository.savedPath)
        assertNull(repository.savedFrom)
        assertTrue(drafts.stored.isEmpty())
    }

    @Test
    fun aMissingSecretWithoutADraftShowsTheError() {
        repository.loadFailure = FileNotFoundException("web/site.age")
        val viewModel = open()
        assertNotNull(viewModel.loadError.value)
        assertFalse(viewModel.isReady.value)
    }

    @Test
    fun newSecretsHaveADraftPerFolder() {
        open(path = null, folder = "web").name.value = "novo"
        settle()
        assertNull(open(path = null, folder = "casa").pendingDraft.value)
        assertEquals("novo", open(path = null, folder = "web").pendingDraft.value!!.edited.name)
    }

    @Test
    fun theFormatKeepsEveryField() {
        val base = EditorForm("site", "", emptyList(), "")
        val edited = EditorForm("sítio", "p\u0000ç", listOf("a" to "1", "a" to "2"), "x".repeat(100_000) + "\n🔑")
        val draft = EditorDraft(base, edited)
        assertEquals(draft, EditorDraft.decode(draft.encode()))
        assertNull(EditorDraft.decode(draft.encode().copyOf(20)))
        assertNull(EditorDraft.decode(ByteArray(0)))
    }
}
