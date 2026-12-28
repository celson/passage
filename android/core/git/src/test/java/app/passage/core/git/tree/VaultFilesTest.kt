package app.passage.core.git.tree

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class VaultFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun createsParentsAndReplacesWhenAsked() {
        val target = File(tmp.root, "web/a.age")
        VaultFiles.writeAtomically(target, byteArrayOf(1), replace = false)
        VaultFiles.writeAtomically(target, byteArrayOf(2), replace = true)

        assertArrayEquals(byteArrayOf(2), target.readBytes())
        assertEquals(listOf("a.age"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun keepsTheExistingFileAndNoTemporaryWhenNotReplacing() {
        val target = tmp.newFile("a.age").apply { writeBytes(byteArrayOf(1)) }

        assertThrows(IOException::class.java) {
            VaultFiles.writeAtomically(target, byteArrayOf(2), replace = false)
        }

        assertArrayEquals(byteArrayOf(1), target.readBytes())
        assertEquals(listOf("a.age"), tmp.root.list()!!.toList())
    }
}
