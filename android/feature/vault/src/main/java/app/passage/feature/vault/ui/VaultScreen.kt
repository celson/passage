package app.passage.feature.vault.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.passage.core.domain.model.SecretItem
import app.passage.core.domain.model.VaultFolder
import app.passage.core.domain.usecase.GetVaultTreeUseCase
import app.passage.core.security.DraftStore
import app.passage.core.security.SavedDraft
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed class VaultUiState {
    data object Loading : VaultUiState()
    data class Success(val rootFolder: VaultFolder) : VaultUiState()
    data class Error(val message: String) : VaultUiState()
}

class VaultViewModel(
    private val getVaultTreeUseCase: GetVaultTreeUseCase,
    draftStore: DraftStore
) : ViewModel() {

    val savedDrafts: StateFlow<List<SavedDraft>> = draftStore.savedDrafts

    init {
        // This ViewModel is created anew each time the vault is unlocked
        draftStore.refresh()
    }

    private val _currentPath = MutableStateFlow<List<String>>(emptyList())
    val currentPath: StateFlow<List<String>> = _currentPath.asStateFlow()

    private val refreshes = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<VaultUiState> = refreshes
        .flatMapLatest {
            getVaultTreeUseCase()
                .onEach { root -> _currentPath.update { existingPath(root, it) } }
                .map<VaultFolder, VaultUiState> { folder -> VaultUiState.Success(folder) }
                .catch { e -> emit(VaultUiState.Error(e.message ?: "Failed to load vault")) }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = VaultUiState.Loading
        )

    /** Reads the vault again: other screens change its files. */
    fun refresh() {
        refreshes.update { it + 1 }
    }

    /** The part of [path] that is still there: a folder goes away with its last secret. */
    private fun existingPath(root: VaultFolder, path: List<String>): List<String> {
        var folder = root
        return path.takeWhile { name ->
            val next = folder.subfolders.find { it.name == name }
            next?.let { folder = it } != null
        }
    }

    private val _searchQuery = MutableStateFlow<String?>(null)

    /** Null while the search is closed. Kept here so it is still there after opening a result. */
    val searchQuery: StateFlow<String?> = _searchQuery.asStateFlow()

    fun search(query: String) {
        _searchQuery.value = query
    }

    fun closeSearch() {
        _searchQuery.value = null
    }

    /** Opens a folder found by the search, which may be anywhere in the vault. */
    fun openFolder(relativePath: String) {
        _currentPath.value = relativePath.split('/')
        closeSearch()
    }

    fun navigateToFolder(folderName: String) {
        _currentPath.value = _currentPath.value + folderName
    }

    fun navigateBack(): Boolean {
        if (_currentPath.value.isNotEmpty()) {
            _currentPath.value = _currentPath.value.dropLast(1)
            return true
        }
        return false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    onSecretClick: (relativePath: String) -> Unit,
    onAddSecretClick: (currentFolder: String) -> Unit,
    onSyncClick: () -> Unit,
    onDraftClick: (SavedDraft) -> Unit,
    viewModel: VaultViewModel
) {
    val uiState by viewModel.uiState.collectAsState()
    val savedDrafts by viewModel.savedDrafts.collectAsState()
    val currentPath by viewModel.currentPath.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()

    LaunchedEffect(Unit) { viewModel.refresh() }

    BackHandler(enabled = searchQuery != null || currentPath.isNotEmpty()) {
        if (searchQuery != null) viewModel.closeSearch() else viewModel.navigateBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val query = searchQuery
                    if (query != null) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { viewModel.search(it) },
                            placeholder = { Text("Buscar nome ou caminho...") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                    } else {
                        Text(if (currentPath.isEmpty()) "Passage Vault" else currentPath.joinToString(" / "))
                    }
                },
                navigationIcon = {
                    if (currentPath.isNotEmpty() && searchQuery == null) {
                        IconButton(onClick = { viewModel.navigateBack() }) {
                            Icon(Icons.Default.ArrowBack, contentDescription = "Voltar")
                        }
                    }
                },
                actions = {
                    if (searchQuery == null) {
                        IconButton(onClick = { viewModel.search("") }) {
                            Icon(Icons.Default.Search, contentDescription = "Buscar")
                        }
                    } else {
                        IconButton(onClick = { viewModel.closeSearch() }) {
                            Icon(Icons.Default.Close, contentDescription = "Fechar busca")
                        }
                    }
                    IconButton(onClick = onSyncClick) {
                        Icon(Icons.Default.Sync, contentDescription = "Sincronizar Git")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { onAddSecretClick(currentPath.joinToString("/")) }
            ) {
                Icon(Icons.Default.Add, contentDescription = "Novo Segredo")
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (val state = uiState) {
                is VaultUiState.Loading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }

                is VaultUiState.Error -> {
                    Text(
                        text = state.message,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }

                is VaultUiState.Success -> if (!searchQuery.isNullOrBlank()) {
                    val query = searchQuery.orEmpty()
                    val results = remember(state.rootFolder, query) { VaultSearch.search(state.rootFolder, query) }
                    if (results.folders.isEmpty() && results.secrets.isEmpty()) {
                        Text(
                            text = "Nada encontrado para \"${query.trim()}\"",
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(24.dp)
                        )
                    }
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(results.folders) { folder ->
                            FolderRow(
                                folder = folder,
                                parentPath = folder.relativePath.substringBeforeLast('/', ""),
                                onClick = { viewModel.openFolder(folder.relativePath) }
                            )
                        }
                        items(results.secrets) { secret ->
                            SecretRow(secret = secret, onClick = { onSecretClick(secret.relativePath) })
                        }
                    }
                } else {
                    // Navigate to current folder in the tree
                    var activeFolder = state.rootFolder
                    for (segment in currentPath) {
                        activeFolder = activeFolder.subfolders.find { it.name == segment } ?: activeFolder
                    }

                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        // Shown in every folder: locking the vault sends the user back to the root
                        items(savedDrafts) { draft ->
                            DraftRow(draft = draft, onClick = { onDraftClick(draft) })
                        }

                        // Subfolders
                        items(activeFolder.subfolders) { subfolder ->
                            FolderRow(
                                folder = subfolder,
                                onClick = { viewModel.navigateToFolder(subfolder.name) }
                            )
                        }

                        // Secrets
                        items(activeFolder.secrets) { secret ->
                            SecretRow(
                                secret = secret,
                                onClick = { onSecretClick(secret.relativePath) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftRow(draft: SavedDraft, onClick: () -> Unit) {
    val path = draft.existingPath
    val message = when {
        path != null -> "Há alterações não salvas em ${path.removeSuffix(".age")}"
        draft.folder.isEmpty() -> "Há um segredo novo não salvo"
        else -> "Há um segredo novo não salvo em ${draft.folder}"
    }
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onClick) { Text("Abrir") }
        }
    }
}

@Composable
fun FolderRow(folder: VaultFolder, onClick: () -> Unit, parentPath: String = "") {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Folder,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column {
            Text(
                text = folder.name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (parentPath.isNotEmpty()) {
                Text(
                    text = parentPath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

@Composable
fun SecretRow(secret: SecretItem, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Key,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column {
            Text(
                text = secret.name,
                style = MaterialTheme.typography.bodyLarge
            )
            if (secret.parentFolder.isNotEmpty()) {
                Text(
                    text = secret.parentFolder,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}
