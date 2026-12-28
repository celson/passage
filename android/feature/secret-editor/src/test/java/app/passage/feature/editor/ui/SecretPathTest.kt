package app.passage.feature.editor.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SecretPathTest {

    @Test
    fun untouchedNameKeepsTheOriginalPath() {
        for (path in listOf("a.age", "web/a.age", "keys/backup.age.age", "web/trailing .age")) {
            assertEquals(path, SecretPath.target(SecretPath.folderOf(path), SecretPath.nameOf(path), path))
        }
    }

    @Test
    fun editedNameIsCleanedAndStaysInTheFolder() {
        assertEquals("web/b.age", SecretPath.target("web", " b.age ", "web/a.age"))
        assertEquals("b.age", SecretPath.target("", "b", "a.age"))
    }

    @Test
    fun newSecretUsesTheCleanName() {
        assertEquals("web/a.age", SecretPath.target("web", "a.age", null))
        assertEquals("a.age", SecretPath.target("", " a ", null))
    }
}
