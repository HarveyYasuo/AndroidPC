package com.harvey.pcruntimeparaandroid

import com.harvey.pcruntimeparaandroid.data.runtime.RuntimeLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class RuntimeLogTest {

    private val tempDir = Files.createTempDirectory("runtime-log-test").toFile()

    @After
    fun cleanUp() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `archivo inexistente devuelve lista vacia`() = runBlocking {
        assertTrue(RuntimeLog.tail(File(tempDir, "missing.log")).isEmpty())
    }

    @Test
    fun `archivo vacio devuelve lista vacia`() = runBlocking {
        val file = File(tempDir, "empty.log").apply { createNewFile() }
        assertTrue(RuntimeLog.tail(file).isEmpty())
    }

    @Test
    fun `archivo pequeno conserva sus lineas`() = runBlocking {
        val file = File(tempDir, "small.log").apply { writeText("uno\r\ndos\n") }
        assertEquals(listOf("uno", "dos"), RuntimeLog.tail(file))
    }

    @Test
    fun `devuelve unicamente las ultimas lineas solicitadas`() = runBlocking {
        val file = File(tempDir, "tail.log").apply { writeText((1..20).joinToString("\n") { "linea-$it" }) }
        assertEquals(listOf("linea-18", "linea-19", "linea-20"), RuntimeLog.tail(file, maxLines = 3))
    }

    @Test
    fun `acota las lineas incluso si el llamador solicita Int MAX`() = runBlocking {
        val file = File(tempDir, "large.log").apply {
            writeText((0 until RuntimeLog.MAX_TAIL_LINES + 50).joinToString("\n") { "entry-$it" })
        }

        val lines = RuntimeLog.tail(file, maxLines = Int.MAX_VALUE)

        assertEquals(RuntimeLog.MAX_TAIL_LINES, lines.size)
        assertEquals("entry-50", lines.first())
        assertEquals("entry-${RuntimeLog.MAX_TAIL_LINES + 49}", lines.last())
    }

    @Test
    fun `archivo mayor que el limite de bytes devuelve las lineas recientes completas`() = runBlocking {
        val file = File(tempDir, "oversized.log").apply {
            writeText("${"x".repeat(5 * 1024 * 1024)}\nreciente-1\nreciente-2\n")
        }

        assertEquals(listOf("reciente-1", "reciente-2"), RuntimeLog.tail(file, maxLines = 2))
    }

    @Test
    fun `errores de lectura se propagan al llamador`() {
        val directory = File(tempDir, "directory.log").apply { mkdir() }

        assertThrows(IOException::class.java) {
            runBlocking { RuntimeLog.tail(directory) }
        }
    }

    @Test
    fun `la cancelacion no se absorbe`() {
        val file = File(tempDir, "cancel.log").apply { writeText("linea\n") }

        assertThrows(CancellationException::class.java) {
            runBlocking { withTimeout(0) { RuntimeLog.tail(file) } }
        }
    }
    @Test
    fun `oculta credenciales y cabeceras del proceso externo`() {
        val credential = "Bearer fake-test-credential"
        assertEquals("[diagnostico sensible omitido]", RuntimeLog.sanitize("Authorization: $credential"))
        assertEquals("[diagnostico sensible omitido]", RuntimeLog.sanitize("refresh_token=fake-test-token"))
        assertEquals("[diagnostico sensible omitido]", RuntimeLog.sanitize("password=test_only"))
    }

    @Test
    fun `oculta URLs rutas personales y blobs extensos`() {
        assertEquals("GET [URL omitida]", RuntimeLog.sanitize("GET https://s.team/q/fake-secret"))
        assertEquals("Error: [ruta privada]", RuntimeLog.sanitize("Error: C:\\Users\\Sample\\Documents\\save.dat"))
        assertTrue(RuntimeLog.sanitize("blob=" + "A".repeat(70)).contains("[valor opaco omitido]"))
        assertEquals("[linea extensa omitida]", RuntimeLog.sanitize("x".repeat(2_049)))
        assertFalse(RuntimeLog.sanitize("ok\nnext").contains("\n"))
    }

    @Test
    fun `append no conserva datos sensibles en disco`() {
        val file = File(tempDir, "safe.log")
        RuntimeLog.append(file, "Authorization: Bearer fake-test-credential")
        assertFalse(file.readText().contains("fake-test-credential"))
        assertTrue(file.readText().contains("[diagnostico sensible omitido]"))
    }

    @Test
    fun `tail oculta credenciales de logs historicos`() = runBlocking {
        val file = File(tempDir, "legacy.log").apply {
            writeText("refresh_token=fake-legacy-token\nseguro")
        }
        assertEquals(listOf("[diagnostico sensible omitido]", "seguro"), RuntimeLog.tail(file))
    }

}
