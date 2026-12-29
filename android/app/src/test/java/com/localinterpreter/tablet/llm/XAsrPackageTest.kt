package com.localinterpreter.tablet.llm

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class XAsrPackageTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** 和官方包一样的结构：顶层目录 + 模型文件 + 用不上的测试录音。 */
    private fun tarBz2(vararg files: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(BZip2CompressorOutputStream(bytes)).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.putArchiveEntry(TarArchiveEntry("pkg/"))
            tar.closeArchiveEntry()
            for ((name, data) in files) {
                val e = TarArchiveEntry(name)
                e.size = data.size.toLong()
                tar.putArchiveEntry(e)
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return bytes.toByteArray()
    }

    private val enc = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val tok = "<blk> 0\n你 1\nhello 2\n".toByteArray()
    private val specs = listOf(
        XAsrPackage.Spec("encoder.int8.onnx", enc.size.toLong(), sha(enc)),
        XAsrPackage.Spec("tokens.txt", tok.size.toLong(), sha(tok)),
    )

    @Test
    fun extractsOnlyListedFilesAndChecksThem() {
        val archive = tarBz2(
            "pkg/encoder.int8.onnx" to enc,
            "pkg/test_wavs/0.wav" to ByteArray(1000),
            "pkg/tokens.txt" to tok,
        )
        val out = File(tmp.root, "xasr")
        File(out, "stale.onnx").apply { parentFile.mkdirs(); writeText("old") }
        var last = 0L
        XAsrPackage.extract(ByteArrayInputStream(archive), out, specs) { last = it }
        assertEquals(setOf("encoder.int8.onnx", "tokens.txt"), out.list()!!.toSet())
        assertArrayEquals(enc, File(out, "encoder.int8.onnx").readBytes())
        assertArrayEquals(tok, File(out, "tokens.txt").readBytes())
        assertEquals((enc.size + tok.size).toLong(), last)
        assertTrue(XAsrPackage.isComplete(out, specs))
        assertTrue(XAsrPackage.hasFiles(out, specs))
    }

    @Test
    fun wrongContentIsRejected() {
        val bad = tok.copyOf().also { it[0] = 'X'.code.toByte() }
        val archive = tarBz2("pkg/encoder.int8.onnx" to enc, "pkg/tokens.txt" to bad)
        try {
            XAsrPackage.extract(ByteArrayInputStream(archive), File(tmp.root, "xasr"), specs)
            fail("应该校验失败")
        } catch (e: RuntimeException) {
            assertTrue(e.message!!.contains("tokens.txt"))
        }
    }

    @Test
    fun missingFileIsRejected() {
        val archive = tarBz2("pkg/encoder.int8.onnx" to enc)
        try {
            XAsrPackage.extract(ByteArrayInputStream(archive), File(tmp.root, "xasr"), specs)
            fail("应该报缺文件")
        } catch (e: RuntimeException) {
            assertTrue(e.message!!.contains("tokens.txt"))
        }
    }

    @Test
    fun directoryPartsInEntryNamesAreIgnored() {
        val archive = tarBz2("../../evil/encoder.int8.onnx" to enc, "/abs/tokens.txt" to tok)
        val out = File(tmp.root, "deep/xasr")
        XAsrPackage.extract(ByteArrayInputStream(archive), out, specs)
        assertTrue(File(out, "encoder.int8.onnx").isFile)
        assertFalse(File(tmp.root, "evil").exists())
    }

    @Test
    fun cancelStopsExtraction() {
        val archive = tarBz2("pkg/encoder.int8.onnx" to enc, "pkg/tokens.txt" to tok)
        var calls = 0
        try {
            XAsrPackage.extract(ByteArrayInputStream(archive), File(tmp.root, "xasr"), specs, isActive = { ++calls < 3 })
            fail("应该被取消")
        } catch (_: InterruptedException) {
        }
    }

    @Test
    fun completeMeansExactSizes() {
        val out = tmp.newFolder("xasr")
        File(out, "encoder.int8.onnx").writeBytes(enc)
        File(out, "tokens.txt").writeBytes(tok + 1)
        assertTrue(XAsrPackage.hasFiles(out, specs))
        assertFalse(XAsrPackage.isComplete(out, specs))
    }

    @Test
    fun fileHash() {
        val f = tmp.newFile("a.bin").apply { writeBytes(enc) }
        assertEquals(sha(enc), XAsrPackage.sha256(f))
    }

    @Test
    fun officialPackageConstants() {
        assertEquals(4, XAsrPackage.FILES.size)
        assertEquals(169_227_953L, XAsrPackage.EXTRACTED_BYTES)
        assertTrue(XAsrPackage.FILES.all { it.sha256.matches(Regex("[0-9a-f]{64}")) })
        assertTrue(XAsrPackage.ARCHIVE_SHA256.matches(Regex("[0-9a-f]{64}")))
    }
}
