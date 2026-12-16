package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FormDemoPackTest {
    @TempDir lateinit var dir: File

    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val pack = FormDemoPack(listOf("$digest  bench-press.mp4", "invalid  held.mp4"))

    private fun writePack(content: String): File {
        val archive = File(dir, FormDemoPack.FILE_NAME)
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (name in listOf("bench-press.mp4", "held.mp4", "SHA256SUMS")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return archive
    }

    @Test
    fun `only APK approved content plays and cached clips cannot bypass removal or replacement`() {
        val archive = writePack("abc")
        assertEquals("abc", pack.clip("bench-press", archive, dir)?.readText())
        assertEquals("abc", pack.clip("bench-press", archive, dir)?.readText())
        assertNull(pack.clip("held", archive, dir))
        assertNull(pack.clip("../bench-press", archive, dir))
        assertNull(pack.clip("bench-press", writePack("xyz"), dir))
        assertNull(pack.clip("bench-press", writePack(""), dir))
        archive.writeText("broken")
        assertNull(pack.clip("bench-press", archive, dir))
        archive.delete()
        assertNull(pack.clip("bench-press", archive, dir))
        assertEquals(0, dir.listFiles()!!.count { it.extension == "tmp" })
    }
}
