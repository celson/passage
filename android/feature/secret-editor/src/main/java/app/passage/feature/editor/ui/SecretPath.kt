package app.passage.feature.editor.ui

/** Maps between the path of a secret in the vault and the folder and name shown in the editor. */
internal object SecretPath {

    fun folderOf(path: String): String = path.substringBeforeLast('/', "")

    fun nameOf(path: String): String = path.substringAfterLast('/').removeSuffix(".age")

    /** A name typed by the user, without surrounding spaces or a redundant extension. */
    fun cleanName(name: String): String = name.trim().removeSuffix(".age")

    /**
     * Path to save to. An untouched name keeps [originalPath] exactly: cleaning up an unusual one
     * (`backup.age.age`) would rename the file when only the password was edited.
     */
    fun target(folder: String, name: String, originalPath: String?): String = when {
        originalPath != null && name == nameOf(originalPath) -> originalPath
        folder.isEmpty() -> "${cleanName(name)}.age"
        else -> "$folder/${cleanName(name)}.age"
    }
}
