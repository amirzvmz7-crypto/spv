package ir.persiantranscriber

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Mic -> Silero VAD -> (Whisper Persian ASR + speaker embedding -> online clustering).
 * Fully offline. Recording never blocks on recognition: segments go through a queue.
 */
class Engine(dir: File) {
    private val sr = 16000

    /** Cosine-similarity threshold. Higher = more speakers get split. */
    @Volatile var threshold = 0.55f

    @Volatile private var running = false
    private val queue = LinkedBlockingQueue<FloatArray>()
    private val centroids = ArrayList<FloatArray>()
    private val counts = ArrayList<Int>()
    private var last = -1
    private var recThread: Thread? = null
    private var workThread: Thread? = null

    private fun p(n: String) = File(dir, n).absolutePath

    private val vad = Vad(
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = p("silero_vad.onnx"),
                threshold = 0.5f,
                minSilenceDuration = 0.45f,
                minSpeechDuration = 0.25f,
                windowSize = 512,
                maxSpeechDuration = 15f
            ),
            sampleRate = sr,
            numThreads = 1,
            provider = "cpu",
            debug = false
        )
    )

    private val asr = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = sr, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = p("encoder.onnx"),
                    decoder = p("decoder.onnx"),
                    language = "fa",
                    task = "transcribe"
                ),
                tokens = p("tokens.txt"),
                numThreads = 4,
                debug = false,
                provider = "cpu",
                modelType = "whisper"
            ),
            decodingMethod = "greedy_search"
        )
    )

    private val spk = SpeakerEmbeddingExtractor(
        config = SpeakerEmbeddingExtractorConfig(
            model = p("speaker.onnx"),
            numThreads = 2,
            debug = false,
            provider = "cpu"
        )
    )

    fun start(
        onLine: (Int, String) -> Unit,
        onState: (String) -> Unit,
        onStopped: () -> Unit
    ) {
        if (running) return
        running = true
        onState("در حال گوش دادن…")

        recThread = Thread {
            val minBuf = AudioRecord.getMinBufferSize(
                sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, sr * 2)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                onState("خطا: دسترسی به میکروفون ممکن نیست")
                running = false
                rec.release()
                return@Thread
            }
            rec.startRecording()
            val buf = ShortArray(512)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val f = FloatArray(n) { buf[it] / 32768f }
                vad.acceptWaveform(f)
                while (!vad.empty()) {
                    queue.put(vad.front().samples)
                    vad.pop()
                }
            }
            rec.stop()
            rec.release()
        }.also { it.start() }

        workThread = Thread {
            while (running || queue.isNotEmpty()) {
                val seg = queue.poll(300, TimeUnit.MILLISECONDS)
                if (seg == null) {
                    if (running) onState("در حال گوش دادن…")
                    continue
                }
                try {
                    val waiting = queue.size
                    onState(if (waiting > 0) "در حال تایپ… ($waiting در صف)" else "در حال تایپ…")
                    if (seg.size < sr / 4) continue
                    val text = transcribe(seg)
                    if (text.length < 2) continue
                    onLine(identify(seg), text)
                } catch (t: Throwable) {
                    onState("خطا: ${t.message}")
                }
            }
            onStopped()
        }.also { it.start() }
    }

    fun stop() {
        running = false
    }

    fun release() {
        running = false
        recThread?.join(3000)
        workThread?.join(60000)
        if (workThread?.isAlive == true) return
        asr.release()
        vad.release()
        spk.release()
    }

    private fun transcribe(x: FloatArray): String {
        val s = asr.createStream()
        s.acceptWaveform(x, sr)
        asr.decode(s)
        val t = asr.getResult(s).text.trim()
        s.release()
        return t
    }

    private fun embed(x: FloatArray): FloatArray {
        val s = spk.createStream()
        s.acceptWaveform(x.copyOf(minOf(x.size, 10 * sr)), sr)
        s.inputFinished()
        val e = spk.compute(s)
        s.release()
        var n = 0f
        for (v in e) n += v * v
        n = sqrt(n) + 1e-9f
        return FloatArray(e.size) { e[it] / n }
    }

    /** Online clustering: match to the closest known speaker or create a new one. */
    private fun identify(seg: FloatArray): Int {
        // Very short segments give unreliable embeddings: keep the previous speaker.
        if (seg.size < (sr * 0.8).toInt() && last >= 0) return last
        val e = embed(seg)
        var best = -1
        var bestSim = -1f
        for (i in centroids.indices) {
            var d = 0f
            val c = centroids[i]
            for (k in e.indices) d += e[k] * c[k]
            if (d > bestSim) { bestSim = d; best = i }
        }
        if (best >= 0 && bestSim >= threshold) {
            val c = centroids[best]
            val n = counts[best]
            val m = FloatArray(c.size) { c[it] * n + e[it] }
            var norm = 0f
            for (v in m) norm += v * v
            norm = sqrt(norm) + 1e-9f
            for (k in m.indices) m[k] /= norm
            centroids[best] = m
            counts[best] = n + 1
        } else {
            centroids.add(e)
            counts.add(1)
            best = centroids.size - 1
        }
        last = best
        return best
    }
}
