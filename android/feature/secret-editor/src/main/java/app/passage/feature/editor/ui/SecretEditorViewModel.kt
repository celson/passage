package app.passage.feature.editor.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.passage.core.domain.model.SecretDetail
import app.passage.core.domain.usecase.GetSecretDetailUseCase
import app.passage.core.domain.usecase.SaveSecretUseCase
import app.passage.core.security.VaultLock
import app.passage.feature.editor.generator.PasswordConfig
import app.passage.feature.editor.generator.PasswordGenerator
import app.passage.feature.editor.generator.PasswordStrength
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed class EditorSaveState {
    data object Idle : EditorSaveState()
    data object Saving : EditorSaveState()
    data class Success(val savedPath: String) : EditorSaveState()
    data class Error(val message: String) : EditorSaveState()
}

class SecretEditorViewModel(
    private val saveSecretUseCase: SaveSecretUseCase,
    private val getSecretDetailUseCase: GetSecretDetailUseCase,
    private val vaultLock: VaultLock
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

    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    val name = MutableStateFlow("")
    val password = MutableStateFlow("")
    val attributes = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val notes = MutableStateFlow("")

    private data class Form(
        val name: String,
        val password: String,
        val attributes: List<Pair<String, String>>,
        val notes: String
    )

    /** The form as it was opened; null until it is ready. */
    private val pristineForm = MutableStateFlow<Form?>(null)

    private val _saveState = MutableStateFlow<EditorSaveState>(EditorSaveState.Idle)
    val saveState: StateFlow<EditorSaveState> = _saveState.asStateFlow()

    private val _passwordStrength = MutableStateFlow<Pair<Double, PasswordStrength>>(
        0.0 to PasswordStrength.VERY_WEAK
    )
    val passwordStrength: StateFlow<Pair<Double, PasswordStrength>> = _passwordStrength.asStateFlow()

    init {
        viewModelScope.launch {
            val form = combine(name, password, attributes, notes, ::Form)
            combine(form, pristineForm, _saveState) { current, pristine, state ->
                pristine != null && current != pristine && state !is EditorSaveState.Success
            }.collect { vaultLock.hasUnsavedEdits = it }
        }
    }

    override fun onCleared() {
        vaultLock.hasUnsavedEdits = false
    }

    fun initialize(folderPath: String, existingSecretPath: String?) {
        // The screen calls this again after rotation; reloading would discard the edits
        if (initialized) return
        initialized = true

        if (!existingSecretPath.isNullOrEmpty()) {
            isEditMode = true
            originalPath = existingSecretPath
            name.value = SecretPath.nameOf(existingSecretPath)
            folder = SecretPath.folderOf(existingSecretPath)

            viewModelScope.launch {
                getSecretDetailUseCase(existingSecretPath).fold(
                    onSuccess = { secret ->
                        password.value = secret.password
                        _passwordStrength.value = PasswordGenerator.calculateStrength(secret.password)
                        attributes.value = secret.attributes
                        notes.value = secret.notes
                        pristineForm.value =
                            Form(SecretPath.nameOf(existingSecretPath), secret.password, secret.attributes, secret.notes)
                        _isReady.value = true
                    },
                    onFailure = { error ->
                        _loadError.value = "Não foi possível abrir o segredo: " +
                            (error.message ?: "falha ao descriptografar")
                    }
                )
            }
        } else {
            isEditMode = false
            folder = folderPath
            // Pre-add common attribute
            attributes.value = listOf("login" to "")
            pristineForm.value = Form(name.value, password.value, attributes.value, notes.value)
            _isReady.value = true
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
                    _saveState.value = EditorSaveState.Success(relativePath)
                },
                onFailure = { error ->
                    _saveState.value = EditorSaveState.Error(
                        error.message ?: "Erro ao criptografar e salvar segredo"
                    )
                }
            )
        }
    }
}
