package app.passage.feature.vault.ui

import app.passage.core.domain.model.SecretItem
import app.passage.core.domain.model.VaultFolder
import java.text.Normalizer

internal class SearchResults(val folders: List<VaultFolder>, val secrets: List<SecretItem>)

/**
 * Finds folders and secrets of the whole vault whose path has every word of a query, ignoring case
 * and accents.
 */
internal object VaultSearch {

    private val accents = Regex("\\p{Mn}+")
    private val spaces = Regex("\\s+")

    fun search(root: VaultFolder, query: String): SearchResults {
        val words = normalize(query).split(spaces).filter { it.isNotEmpty() }
        if (words.isEmpty()) return SearchResults(emptyList(), emptyList())

        fun matches(text: String) = normalize(text).let { path -> words.all { it in path } }

        val folders = mutableListOf<VaultFolder>()
        val secrets = mutableListOf<SecretItem>()
        fun visit(folder: VaultFolder, insideMatch: Boolean) {
            secrets += folder.secrets.filter { matches(it.relativePath.removeSuffix(".age")) }
            folder.subfolders.forEach { subfolder ->
                // Everything below a match matches too: listing only the topmost folder is enough
                val found = insideMatch || matches(subfolder.relativePath)
                if (found && !insideMatch) folders += subfolder
                visit(subfolder, found)
            }
        }
        visit(root, insideMatch = false)

        // Secrets found by their own name come before those found by the folder they are in
        return SearchResults(folders, secrets.sortedBy { !matches(it.name) })
    }

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(accents, "").lowercase()
}
