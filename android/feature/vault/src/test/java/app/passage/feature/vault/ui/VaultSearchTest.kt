package app.passage.feature.vault.ui

import app.passage.core.domain.model.SecretItem
import app.passage.core.domain.model.VaultFolder
import org.junit.Assert.assertEquals
import org.junit.Test

class VaultSearchTest {

    private fun secret(path: String) =
        SecretItem(path.substringAfterLast('/'), "$path.age", path.substringBeforeLast('/', ""), 0L)

    private val root = VaultFolder(
        "Root", "",
        listOf(
            VaultFolder(
                "trabalho", "trabalho",
                listOf(VaultFolder("aws", "trabalho/aws", emptyList(), listOf(secret("trabalho/aws/producao")))),
                listOf(secret("trabalho/github"))
            ),
            VaultFolder("Finan\u00e7as", "Finan\u00e7as", emptyList(), listOf(secret("Finan\u00e7as/Ita\u00fa")))
        ),
        listOf(secret("aws-pessoal"), secret("wifi"))
    )

    private fun search(query: String): Pair<List<String>, List<String>> = VaultSearch.search(root, query).let { found ->
        found.folders.map { it.relativePath } to found.secrets.map { it.relativePath.removeSuffix(".age") }
    }

    @Test
    fun findsASecretInsideFolders() =
        assertEquals(emptyList<String>() to listOf("trabalho/github"), search("GitHub"))

    @Test
    fun findsByFolderAndListsOnlyTheTopmostOne() =
        assertEquals(listOf("trabalho") to listOf("trabalho/github", "trabalho/aws/producao"), search("trab"))

    @Test
    fun findsByPartOfThePath() {
        assertEquals(listOf("trabalho/aws") to listOf("trabalho/aws/producao"), search("trabalho/aws"))
        assertEquals(emptyList<String>() to listOf("trabalho/aws/producao"), search("aws/prod"))
    }

    @Test
    fun everyWordMustBeInThePathInAnyOrder() {
        assertEquals(emptyList<String>() to listOf("trabalho/aws/producao"), search(" prod  trabalho "))
        assertEquals(emptyList<String>() to emptyList<String>(), search("prod wifi"))
    }

    @Test
    fun ignoresAccents() {
        assertEquals(emptyList<String>() to listOf("Finan\u00e7as/Ita\u00fa"), search("itau"))
        assertEquals(listOf("Finan\u00e7as") to listOf("Finan\u00e7as/Ita\u00fa"), search("financas"))
    }

    @Test
    fun matchesByNameComeFirst() =
        assertEquals(listOf("trabalho/aws") to listOf("aws-pessoal", "trabalho/aws/producao"), search("aws"))

    @Test
    fun theFileExtensionIsNotPartOfThePath() =
        assertEquals(emptyList<String>() to emptyList<String>(), search(".age"))
}
