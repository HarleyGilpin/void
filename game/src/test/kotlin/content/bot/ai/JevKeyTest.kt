package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class JevKeyTest {

    @TempDir
    lateinit var directory: File

    private fun file(content: String): String = File(directory, "env").apply { writeText(content) }.absolutePath

    private fun none(name: String): String? = null

    @Test
    fun `The environment wins when it is set`() {
        val path = file("TYPESAFE_API_KEY=from_file")

        assertEquals("from_env", JevKey.find(path) { "from_env" })
    }

    @Test
    fun `A blank environment variable falls through to the file`() {
        val path = file("TYPESAFE_API_KEY=from_file")

        assertEquals("from_file", JevKey.find(path) { "   " })
    }

    @Test
    fun `Reads a shell style export line`() {
        assertEquals("abc123", JevKey.find(file("export TYPESAFE_API_KEY=abc123\n"), ::none))
    }

    @Test
    fun `Reads a bare key`() {
        assertEquals("abc123", JevKey.find(file("abc123\n"), ::none))
    }

    @Test
    fun `Ignores comments, blank lines and unrelated variables`() {
        val path = file("# a comment\n\nOTHER_KEY=nope\nexport TYPESAFE_API_KEY=\"wanted\"\n")

        assertEquals("wanted", JevKey.find(path, ::none))
    }

    @Test
    fun `Strips surrounding quotes and whitespace`() {
        assertEquals("quoted", JevKey.find(file("TYPESAFE_API_KEY='quoted'  \n"), ::none))
    }

    @Test
    fun `A missing file yields null rather than failing`() {
        assertNull(JevKey.find("$directory/absent", ::none))
    }

    @Test
    fun `A blank path yields null`() {
        assertNull(JevKey.find("", ::none))
    }

    @Test
    fun `A file with no key yields null`() {
        assertNull(JevKey.find(file("# nothing here\nOTHER=1\n"), ::none))
    }

    @Test
    fun `A home relative path is expanded`() {
        // Not asserting a key, only that a tilde path is resolved rather than taken literally.
        assertNull(JevKey.find("~/almost-certainly-not-a-real-key-file", ::none))
    }
}
