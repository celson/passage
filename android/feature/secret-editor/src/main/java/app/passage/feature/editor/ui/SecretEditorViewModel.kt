package app.passage.feature.editor.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.passage.core.domain.model.SecretDetail
import app.passage.core.domain.usecase.GetSecretDetailUseCase
import app.passage.core.domain.usecase.SaveSecretUseCase
import app.passage.core.security.DraftStore
import app.passage.feature.editor.generator.PasswordConfig
import app.passage.feature.editor.generator.PasswordGenerator
import app.passage.feature.editor.generator.PasswordStrength
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.io.FileNotFoundException

sealed class EditorSaveState {
    data object Idle : EditorSaveState()
    data object Saving : EditorSaveState()
    data class Success(val savedPath: String) : EditorSaveState()
    data class Error(val message: String) : EditorSaveState()
}

/** Edits left by an earlier visit, waiting for the user to restore or discard them. */
data class PendingDraft(
    val edited: EditorForm,
    val secretChanged: Boolean = false,
    /** The secret is gone, so saving creates a new one. */
    val secretMissing: Boolean = false
)

class SecretEditorViewModel(
    private val saveSecretUseCase: SaveSecretUseCase,
    private val getSecretDetailUseCase: GetSecretDetailUseCase,
    private val drafts: DraftStore
) : ViewModel() {

    var folder: String = ""
        private set

    var isEditMode: Boolean = false
        private set

    private var initialized = false
    private var originalPath: String? = null

    /** False until the form may be saved: an existing secret has to be loaded first. */
    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    /** The secret had no password to begin with, such as one that only holds a 2FA code. */
    var isPasswordOptional: Boolean = false
        private set

    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    val name = MutableStateFlow("")
    val password = MutableStateFlow("")
    val attributes = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val notes = MutableStateFlow("")

    /** The form as it was opened; null until it is ready. */
    private var pristineForm: EditorForm? = null

    private val _pendingDraft = MutableStateFlow<PendingDraft?>(null)
    val pendingDraft: StateFlow<PendingDraft?> = _pendingDraft.asStateFlow()

    private var draftKey = ""
    private var draftStored = false

    /** True while the latest edits could not be stored: locking the vault would lose them. */
    private val _draftFailed = MutableStateFlow(false)
    val draftFailed: StateFlow<Boolean> = _draftFailed.asStateFlow()

    /** True once the edits were saved or discarded: nothing is left to keep. */
    private var finished = false

    private val _saveState = MutableStateFlow<EditorSaveState>(EditorSaveState.Idle)
    val saveState: StateFlow<EditorSaveState> = _saveState.asStateFlow()

    private val _passwordStrength = MutableStateFlow<Pair<Double, PasswordStrength>>(
        0.0 to PasswordStrength.VERY_WEAK
    )
    val passwordStrength: StateFlow<Pair<Double, PasswordStrength>> = _passwordStrength.asStateFlow()

    init {
        // The vault may lock before the pause in typing that stores the draft
        drafts.setBeforeLock {
            // Locking now would interrupt a save that the user already asked for
            storeDraft() && _saveState.value !is EditorSaveState.Saving
        }
        viewModelScope.launch {
            // Covers the app being killed, which gives no warning
            @OptIn(FlowPreview::class)
            combine(name, password, attributes, notes, ::EditorForm)
                .debounce(DRAFT_DELAY_MS)
                .collect { storeDraft() }
        }
    }

    override fun onCleared() {
        drafts.setBeforeLock(null)
        storeDraft()
    }

    private fun currentForm() = EditorForm(name.value, password.value, attributes.value, notes.value)

    /**
     * Returns false if there are edits that could not be stored. Always on the main thread, so a
     * late write cannot bring back a draft that was deleted.
     */
    private fun storeDraft(): Boolean {
        val base = pristineForm ?: return true
        if (finished || _pendingDraft.value != null) return true

        val edited = currentForm()
        if (edited != base) {
            // Also fails when the vault is already locked; the draft was stored right before that
            val saved = runCatching { drafts.save(draftKey, EditorDraft(base, edited).encode()) }.isSuccess
            if (saved) draftStored = true
            _draftFailed.value = !saved
            return saved
        }
        if (draftStored) {
            drafts.delete(draftKey)
            draftStored = false
        }
        _draftFailed.value = false
        return true
    }

    /** Opens the form for editing, offering the draft of an earlier visit if there is one. */
    private fun onFormLoaded(loaded: EditorForm) {
        val draft = drafts.load(draftKey)?.let(EditorDraft::decode)
        if (draft != null) {
            draftStored = true
            // Equal when the app was closed right after saving
            if (draft.edited != loaded) {
                _pendingDraft.value = PendingDraft(draft.edited, secretChanged = draft.base != loaded)
            }
        }
        isPasswordOptional = isEditMode && loaded.password.isBlank()
        pristineForm = loaded
        _isReady.value = true
    }

    /**
     * A sync may rename or remove a secret that has a draft. Offers it as a new secret, in the same
     * folder. Returns false when there is nothing to offer.
     */
    private fun offerDraftOfMissingSecret(): Boolean {
        val draft = drafts.load(draftKey)?.let(EditorDraft::decode) ?: return false
        isEditMode = false
        originalPath = null
        draftStored = true
        isPasswordOptional = draft.base.password.isBlank()
        _pendingDraft.value = PendingDraft(draft.edited, secretMissing = true)
        pristineForm = currentForm()
        _isReady.value = true
        return true
    }

    fun restoreDraft() {
        val draft = _pendingDraft.value ?: return
        name.value = draft.edited.name
        onPasswordChanged(draft.edited.password)
        attributes.value = draft.edited.attributes
        notes.value = draft.edited.notes
        _pendingDraft.value = null
    }

    fun discardDraft() {
        drafts.delete(draftKey)
        draftStored = false
        _pendingDraft.value = null
    }

    /** The user closed the editor without saving. */
    fun discardEdits() {
        // A form that never opened has no edits, but may have a draft that was not offered yet
        if (_isReady.value) finish()
    }

    private fun finish() {
        finished = true
        drafts.delete(draftKey)
    }

    fun initialize(folderPath: String, existingSecretPath: String?) {
        // The screen calls this again after rotation; reloading would discard the edits
        if (initialized) return
        initialized = true

        if (!existingSecretPath.isNullOrEmpty()) {
            isEditMode = true
            originalPath = existingSecretPath
            draftKey = DraftStore.editKey(existingSecretPath)
            name.value = SecretPath.nameOf(existingSecretPath)
            folder = SecretPath.folderOf(existingSecretPath)

            viewModelScope.launch {
                getSecretDetailUseCase(existingSecretPath).fold(
                    onSuccess = { secret ->
                        password.value = secret.password
                        _passwordStrength.value = PasswordGenerator.calculateStrength(secret.password)
                        attributes.value = secret.attributes
                        notes.value = secret.notes
                        // The name can be edited while the secret loads, so it is not read from the form
                        onFormLoaded(currentForm().copy(name = SecretPath.nameOf(existingSecretPath)))
                    },
                    onFailure = { error ->
                        if (error !is FileNotFoundException || !offerDraftOfMissingSecret()) {
                            _loadError.value = "Não foi possível abrir o segredo: " +
                                (error.message ?: "falha ao descriptografar")
                        }
                    }
                )
            }
        } else {
            isEditMode = false
            folder = folderPath
            draftKey = DraftStore.newKey(folderPath)
            // Pre-add common attribute
            attributes.value = listOf("login" to "")
            onFormLoaded(currentForm())
        }
    }

    fun onPasswordChanged(newPassword: String) {
        password.value = newPassword
        _passwordStrength.value = PasswordGenerator.calculateStrength(newPassword)
    }

    fun generateNewPassword(config: PasswordConfig = PasswordConfig()) {
        val generated = PasswordGenerator.generate(config)
        onPasswordChanged(generated)
    }

    fun addAttribute(key: String = "", value: String = "") {
        attributes.value = attributes.value + (key to value)
    }

    fun updateAttribute(index: Int, key: String, value: String) {
        val current = attributes.value.toMutableList()
        if (index in current.indices) {
            current[index] = key to value
            attributes.value = current
        }
    }

    fun removeAttribute(index: Int) {
        val current = attributes.value.toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            attributes.value = current
        }
    }

    /** The screen leaves when [saveState] becomes Success, so a rotation while saving is harmless. */
    fun save() {
        // Saving an unloaded form would replace the secret with blank fields
        val state = _saveState.value
        if (!_isReady.value || state is EditorSaveState.Saving || state is EditorSaveState.Success) return

        val relativePath = SecretPath.target(folder, name.value, originalPath)
        if (relativePath != originalPath) {
            SecretNameValidator.validate(SecretPath.cleanName(name.value))?.let { message ->
                _saveState.value = EditorSaveState.Error(message)
                return
            }
        }

        val secretDetail = SecretDetail(
            name = SecretPath.nameOf(relativePath),
            relativePath = relativePath,
            password = password.value,
            attributes = attributes.value,
            notes = notes.value
        )

        _saveState.value = EditorSaveState.Saving
        viewModelScope.launch {
            saveSecretUseCase(relativePath, secretDetail, originalPath = originalPath).fold(
                onSuccess = {
                    finish()
                    _saveState.value = EditorSaveState.Success(relativePath)
                },
                onFailure = { error ->
                    _saveState.value = EditorSaveState.Error(
                        error.message ?: "Erro ao criptografar e salvar segredo"
                    )
                }
            )
            // The screen may have gone off in the meantime
            drafts.onLockUnblocked()
        }
    }

    private companion object {
        const val DRAFT_DELAY_MS = 500L
    }
}
