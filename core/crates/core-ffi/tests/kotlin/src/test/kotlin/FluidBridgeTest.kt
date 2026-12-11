import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import uniffi.local_interpreter_core.FfiCutReason
import uniffi.local_interpreter_core.FfiEngineConfig
import uniffi.local_interpreter_core.FfiFluidEvent
import uniffi.local_interpreter_core.FfiFluidOptions
import uniffi.local_interpreter_core.FfiTranslateRequest
import uniffi.local_interpreter_core.FluidListener
import uniffi.local_interpreter_core.LocalEngine

/**
 * Drives a fluid session through the generated Kotlin bindings, as the app will: load the engine,
 * push microphone-sized PCM16 chunks, receive events on a listener.
 *
 * Needs SHERPA_ONNX_LIB (folder), STREAMING_ASR_DIR, LI_TINY_GGUF and APP_ASSETS
 * (android/app/src/main/assets); skipped otherwise (fails instead when CI_REQUIRE_MODELS is set). The tiny model only writes "\n", so this
 * checks the bridge, not the translation.
 */
class FluidBridgeTest {
    private fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotEmpty() }

    /** 16 kHz mono 16-bit PCM WAV -> the raw little-endian sample bytes. */
    private fun wavPcm16(file: File): ByteArray {
        val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(12)
        while (buf.remaining() >= 8) {
            val id = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
            val size = buf.int
            if (id == "fmt ") {
                val start = buf.position()
                assertEquals("PCM", 1, buf.short.toInt())
                assertEquals("mono", 1, buf.short.toInt())
                assertEquals("16 kHz", 16000, buf.int)
                buf.position(start + size)
            } else if (id == "data") {
                return ByteArray(size).also { buf.get(it) }
            } else {
                buf.position(buf.position() + size + (size and 1))
            }
        }
        error("no data chunk in $file")
    }

    @Test
    fun fluidSessionDeliversEventsThroughTheBindings() {
        val lib = env("SHERPA_ONNX_LIB")
        val asr = env("STREAMING_ASR_DIR")
        val gguf = env("LI_TINY_GGUF")
        val assets = env("APP_ASSETS")
        val ready = lib != null && asr != null && gguf != null && assets != null
        val why = "needs SHERPA_ONNX_LIB, STREAMING_ASR_DIR, LI_TINY_GGUF, APP_ASSETS"
        // CI sets CI_REQUIRE_MODELS so a missing model fails instead of silently skipping.
        if (env("CI_REQUIRE_MODELS") != null) assertTrue(why, ready) else assumeTrue(why, ready)

        val engine = LocalEngine.load(
            FfiEngineConfig(
                libDir = lib,
                streamingAsrDir = asr!!,
                streamingAsrThreads = 1,
                vadModel = File(assets, "silero_vad.onnx").path,
                pauseMs = 400u,
                maxSentenceSeconds = 0f,
                sensevoiceModel = null,
                sensevoiceTokens = null,
                sensevoiceThreads = 1,
                translatorModel = gguf!!,
                translatorThreads = 2,
                translatorCtx = 1024u,
            )
        )
        val events = CopyOnWriteArrayList<FfiFluidEvent>()
        val session = engine.startFluid(
            FfiFluidOptions(
                sourceLang = null, targetLang = null, terms = emptyList(),
                guess = false, tune = true, step = 3u, maxStep = 5u, pinTranslator = true,
                split = true, noiseFloor = null,
            ),
            object : FluidListener {
                override fun onEvent(event: FfiFluidEvent) {
                    events.add(event)
                }
            },
        )
        val pcm = wavPcm16(File(assets, "test_zh.wav"))
        // 20 ms AudioRecord reads.
        var at = 0
        while (at < pcm.size) {
            val n = minOf(640, pcm.size - at)
            session.pushPcm16(pcm.copyOfRange(at, at + n))
            at += n
        }
        val summary = session.finish()

        assertEquals((pcm.size / 2).toULong(), summary.samples)
        assertTrue("the recording has speech", summary.sentences >= 1u)
        val ends = events.filterIsInstance<FfiFluidEvent.SentenceEnd>()
        assertEquals(summary.sentences.toInt(), ends.size)
        assertEquals(ends.map { it.sentence }.sorted().distinct(), ends.map { it.sentence })
        assertEquals(
            summary.sentences,
            summary.cutsPause + summary.cutsLong + summary.cutsForced,
        )
        assertEquals(summary.cutsLong + summary.cutsForced, ends.count { it.reason != FfiCutReason.PAUSE }.toULong())
        assertTrue(events.any { it is FfiFluidEvent.Source && it.text.isNotEmpty() })
        val finalSources = events.filterIsInstance<FfiFluidEvent.FinalSource>().map { it.sentence }
        val finals = events.filterIsInstance<FfiFluidEvent.Final>().map { it.translation.sentence }
        assertTrue(finals.isNotEmpty())
        assertEquals(finalSources, finals)
        assertTrue(events.none { it is FfiFluidEvent.Failed })

        // Finished sessions ignore audio and report nothing more.
        session.pushPcm16(ByteArray(640))
        assertEquals(0uL, session.stop().samples)

        val t = engine.translate(
            FfiTranslateRequest(
                text = "Hello.", sourceLang = "en", targetLang = "zh", terms = emptyList(),
                prefix = "", guess = "", maxTokens = 4u,
            )
        )
        assertTrue(t.stats.generatedTokens in 1u..4u)
        println("bridge ok: ${summary.sentences} sentences (${ends.map { it.reason }}), ${events.size} events, " +
            "translator cpus ${summary.translatorCpus} (${summary.translatorThreads} threads), " +
            "backend ${engine.backendSummary()}")
        session.close()
        engine.close()
    }
}
