package app.passage.crypto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Clean Kotlin facade wrapping the native UniFFI age engine.
 */
class AgeCryptoManager {

    /**
     * Generates a new random X25519 age keypair.
     */
    suspend fun generateKeyPair(): AgeKeyPair = withContext(Dispatchers.Default) {
        generateKeypair()
    }

    /**
     * Derives the public recipient (`age1...`) from an age secret key (`AGE-SECRET-KEY-1...`).
     */
    suspend fun deriveRecipient(secretIdentity: String): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            identityToRecipient(secretIdentity)
        }
    }

    /**
     * Criptografa o texto/segredo para os destinatários (recipients).
     *
     * O padrão é o formato binário do age, o mesmo que o gopass grava e espera ler: o backend
     * age do gopass não lê arquivos com ASCII armor (`-----BEGIN AGE ENCRYPTED FILE-----`).
     */
    suspend fun encryptSecret(
        secret: GopassSecret,
        recipients: List<String>,
        armor: Boolean = false
    ): Result<ByteArray> = withContext(Dispatchers.Default) {
        runCatching {
            val bytes = serializeGopassSecret(secret).toByteArray(Charsets.UTF_8)
            try {
                encryptBytes(bytes, recipients, armor)
            } finally {
                bytes.fill(0)
            }
        }
    }

    /**
     * Re-encrypts an existing secret with the edits of [secret] applied onto its original text, so
     * the lines the model does not describe (free text, order, bare URIs) survive the edit.
     */
    suspend fun updateSecret(
        encryptedExisting: ByteArray,
        identities: List<String>,
        secret: GopassSecret,
        recipients: List<String>
    ): Result<ByteArray> = withContext(Dispatchers.Default) {
        runCatching {
            val original = decryptBytes(encryptedExisting, identities, null)
            var updated: ByteArray? = null
            try {
                // A lossy decode would corrupt non-UTF-8 content on the way back
                val text = runCatching { original.decodeToString(throwOnInvalidSequence = true) }
                    .getOrElse {
                        throw IllegalStateException("O segredo não é texto UTF-8 e não pode ser editado aqui", it)
                    }
                val bytes = updateGopassSecret(text, secret).toByteArray(Charsets.UTF_8)
                updated = bytes
                encryptBytes(bytes, recipients, false)
            } finally {
                original.fill(0)
                updated?.fill(0)
            }
        }
    }

    /**
     * Descriptografa o conteúdo de um arquivo `.age` e retorna o segredo gopass estruturado.
     */
    suspend fun decryptSecret(
        encryptedBytes: ByteArray,
        identities: List<String>,
        passphrase: String? = null
    ): Result<GopassSecret> = withContext(Dispatchers.Default) {
        runCatching {
            val decryptedBytes = decryptBytes(encryptedBytes, identities, passphrase)
            val text = decryptedBytes.toString(Charsets.UTF_8)
            parseGopassSecret(text)
        }
    }

    /**
     * Extrai os destinatários de um arquivo `.age-recipients`.
     */
    fun parseRecipients(fileContent: String): List<String> {
        return parseRecipientsFile(fileContent)
    }

    /**
     * Extracts the age secret keys from a gopass identities file, which is an age file protected
     * by a passphrase, or from plain text containing `AGE-SECRET-KEY-1...` lines.
     */
    suspend fun importIdentities(content: ByteArray, passphrase: String?): Result<List<String>> =
        withContext(Dispatchers.Default) {
            runCatching {
                val text = if (looksLikeAgeFile(content)) {
                    decryptBytes(content, emptyList(), passphrase?.takeIf { it.isNotEmpty() })
                        .toString(Charsets.UTF_8)
                } else {
                    content.toString(Charsets.UTF_8)
                }
                val identities = text.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith(IDENTITY_PREFIX, ignoreCase = true) }
                    .map { it.uppercase() }
                    .distinct()
                    .toList()
                require(identities.isNotEmpty()) { "Nenhuma chave AGE-SECRET-KEY encontrada no conteúdo" }
                identities.forEach { identityToRecipient(it) }
                identities
            }
        }

    private fun looksLikeAgeFile(content: ByteArray): Boolean {
        val head = content.take(40).toByteArray().toString(Charsets.US_ASCII)
        return head.startsWith("age-encryption.org/") || head.startsWith("-----BEGIN AGE ENCRYPTED FILE")
    }

    private companion object {
        const val IDENTITY_PREFIX = "AGE-SECRET-KEY-"
    }
}
