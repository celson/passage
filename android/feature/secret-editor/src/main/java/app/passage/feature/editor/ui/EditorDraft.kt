package app.passage.feature.editor.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** What the user can edit. */
data class EditorForm(
    val name: String,
    val password: String,
    val attributes: List<Pair<String, String>>,
    val notes: String
)

/** Unsaved edits, with the form they started from: it tells whether the secret changed since. */
data class EditorDraft(val base: EditorForm, val edited: EditorForm) {

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeForm(base)
            out.writeForm(edited)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val VERSION = 1

        /** Null when [bytes] are damaged or come from another version of the format. */
        fun decode(bytes: ByteArray): EditorDraft? = runCatching {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                check(input.readByte().toInt() == VERSION)
                EditorDraft(input.readForm(), input.readForm())
            }
        }.getOrNull()

        private fun DataOutputStream.writeForm(form: EditorForm) {
            writeText(form.name)
            writeText(form.password)
            writeInt(form.attributes.size)
            form.attributes.forEach { (key, value) ->
                writeText(key)
                writeText(value)
            }
            writeText(form.notes)
        }

        private fun DataInputStream.readForm() = EditorForm(
            name = readText(),
            password = readText(),
            attributes = List(readInt()) { readText() to readText() },
            notes = readText()
        )

        // Not writeUTF, which cannot hold more than 64 KB
        private fun DataOutputStream.writeText(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataInputStream.readText(): String {
            val size = readInt()
            check(size in 0..available())
            return ByteArray(size).also { readFully(it) }.toString(Charsets.UTF_8)
        }
    }
}
