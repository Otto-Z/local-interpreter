package com.localinterpreter.tablet.llm

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * 流体模式用的流式识别模型（x-asr 480ms 中英双语带标点，int8）。
 *
 * sherpa-onnx 只在 GitHub Release（asr-models）里发这个模型的 tar.bz2 包，App 下载整包、核对整包的 SHA-256，
 * 再只解出识别要用的 4 个文件，每个文件边写边算 SHA-256、和下面记的值对上才算装好。
 * 哈希值是 2026-12-29 从官方包算出来的；CI（rust-and-macos.yml）也用同一个整包哈希。
 * 纯 JVM 代码，单元测试见 XAsrPackageTest。
 */
internal object XAsrPackage {
    const val URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05.tar.bz2"
    const val ARCHIVE_BYTES = 133_895_136L
    const val ARCHIVE_SHA256 = "fa5f63d618e5a01526e275a358bb7772e403f84808a4769fba52cffd8160bf74"

    data class Spec(val name: String, val bytes: Long, val sha256: String)

    /** 文件名和 FluidAsr.loadRecognizer、Rust 的 StreamingAsrConfig::from_dir 找的一致。 */
    val FILES = listOf(
        Spec("encoder.int8.onnx", 155_278_641L, "908596dcc137a73b95be908ca55e88caa1b3dbbe8027c171615f4b0609c5eb1e"),
        Spec("decoder.onnx", 11_309_084L, "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257"),
        Spec("joiner.int8.onnx", 2_581_422L, "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3"),
        Spec("tokens.txt", 58_806L, "b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c"),
    )
    val EXTRACTED_BYTES: Long = FILES.sumOf { it.bytes }

    /** 4 个文件都在（调试时 adb push 进来的目录用这个判断，不要求是同一个版本）。 */
    fun hasFiles(dir: File, specs: List<Spec> = FILES): Boolean = specs.all { File(dir, it.name).isFile }

    /** 4 个文件都在、大小和官方包里的一样（App 自己下载解压的目录用这个判断；哈希在解压时已经核对过）。 */
    fun isComplete(dir: File, specs: List<Spec> = FILES): Boolean =
        specs.all { File(dir, it.name).let { f -> f.isFile && f.length() == it.bytes } }

    /** 整个文件的 SHA-256（十六进制小写）。[isActive] 返回 false 时中途放弃并抛 [InterruptedException]。 */
    fun sha256(file: File, isActive: () -> Boolean = { true }): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                if (!isActive()) throw InterruptedException("cancelled")
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return hex(md.digest())
    }

    /**
     * 从 tar.bz2 包里解出 [specs] 列的文件（按文件名匹配，不管包里的目录），写进 [outDir]（先清空）。
     * 包里别的文件（测试录音、脚本）跳过。每个文件的大小和 SHA-256 都要对上，缺文件或对不上就抛异常，
     * 这时 [outDir] 里可能留着半成品，调用方负责删掉。[onProgress] 报告已经写出的字节数。
     */
    fun extract(
        archive: InputStream,
        outDir: File,
        specs: List<Spec> = FILES,
        isActive: () -> Boolean = { true },
        onProgress: (Long) -> Unit = {},
    ) {
        outDir.deleteRecursively()
        if (!outDir.mkdirs()) throw RuntimeException("建不了目录 $outDir")
        val pending = specs.associateBy { it.name }.toMutableMap()
        var written = 0L
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(archive, 1 shl 16))).use { tar ->
            while (pending.isNotEmpty()) {
                if (!isActive()) throw InterruptedException("cancelled")
                val entry = tar.nextEntry ?: break
                if (entry.isDirectory) continue
                // 只认文件名，目录部分丢掉：输出路径只会是 outDir/<specs 里的名字>，包里写了「../」也出不了这个目录。
                val spec = pending.remove(entry.name.substringAfterLast('/')) ?: continue
                val md = MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                File(outDir, spec.name).outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var lastReport = written
                    while (true) {
                        if (!isActive()) throw InterruptedException("cancelled")
                        val n = tar.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        bytes += n
                        written += n
                        if (written - lastReport > 1 shl 20) {
                            lastReport = written
                            onProgress(written)
                        }
                    }
                }
                val sha = hex(md.digest())
                if (bytes != spec.bytes || sha != spec.sha256) {
                    throw RuntimeException("${spec.name} 校验不对（${bytes} 字节，SHA-256 ${sha.take(12)}…）")
                }
                onProgress(written)
            }
        }
        if (pending.isNotEmpty()) {
            throw RuntimeException("模型包里缺文件：${pending.keys.joinToString()}")
        }
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
