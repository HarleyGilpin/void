package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import java.io.File

/**
 * Finds the activity-selection api key.
 *
 * The environment alone is not dependable here: `:game:run` forks from a long lived gradle daemon
 * that captured its environment when it started, tool and ide shells don't source the user's
 * profile, and a service may run with none of it. So an absent variable falls back to a key file.
 *
 * The file may be a bare key or a shell style `TYPESAFE_API_KEY=...` line, so the same file can be
 * sourced by a shell and read here.
 */
object JevKey {
    private const val VARIABLE = "TYPESAFE_API_KEY"
    private val logger = InlineLogger("JevKey")

    fun find(path: String, environment: (String) -> String? = System::getenv): String? {
        val variable = environment(VARIABLE)
        if (!variable.isNullOrBlank()) {
            return variable.trim()
        }
        val file = file(path) ?: return null
        val key = read(file)
        if (key == null) {
            logger.warn { "No $VARIABLE found in '${file.path}'." }
            return null
        }
        logger.info { "$VARIABLE not set; read from '${file.path}'." }
        return key
    }

    private fun file(path: String): File? {
        if (path.isBlank()) {
            return null
        }
        val expanded = if (path.startsWith("~")) System.getProperty("user.home") + path.removePrefix("~") else path
        val file = File(expanded)
        if (!file.isFile) {
            return null
        }
        return file
    }

    internal fun read(file: File): String? {
        val lines = try {
            file.readLines()
        } catch (exception: Exception) {
            logger.warn(exception) { "Unable to read '${file.path}'." }
            return null
        }
        for (raw in lines) {
            val line = raw.trim().removePrefix("export ").trim()
            if (line.isEmpty() || line.startsWith("#")) {
                continue
            }
            val key = if (line.startsWith("$VARIABLE=")) {
                line.removePrefix("$VARIABLE=")
            } else if (!line.contains("=")) {
                line
            } else {
                continue
            }
            val trimmed = key.trim().trim('"', '\'')
            if (trimmed.isNotEmpty()) {
                return trimmed
            }
        }
        return null
    }
}
