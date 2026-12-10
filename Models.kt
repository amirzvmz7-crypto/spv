package ir.persiantranscriber

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Downloads the models once (about 400 MB). After that the app works fully offline. */
object Models {
    // "base" = faster but less accurate, "small" = good balance, "medium" = best but heavy.
    const val WHISPER = "small"

    class F(val name: String, val url: String)

    private const val HF = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-$WHISPER/resolve/main"
    private const val GH = "https://github.com/k2-fsa/sherpa-onnx/releases/download"

    val files = listOf(
        F("silero_vad.onnx", "$GH/asr-models/silero_vad.onnx"),
        F("speaker.onnx", "$GH/speaker-recongition-models/3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx"),
        F("encoder.onnx", "$HF/$WHISPER-encoder.int8.onnx"),
        F("decoder.onnx", "$HF/$WHISPER-decoder.int8.onnx"),
        F("tokens.txt", "$HF/$WHISPER-tokens.txt")
    )

    fun dir(c: Context): File = File(c.filesDir, "models-$WHISPER").apply { mkdirs() }

    fun ready(c: Context): Boolean = files.all { File(dir(c), it.name).length() > 0 }

    fun download(c: Context, onProgress: (String) -> Unit) {
        val d = dir(c)
        for ((i, f) in files.withIndex()) {
            val out = File(d, f.name)
            if (out.length() > 0) continue
            val tmp = File(d, f.name + ".part")
            val conn = URL(f.url).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "PersianTranscriber/1.0")
            if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}: ${f.url}")
            val total = conn.contentLengthLong
            var done = 0L
            var lastReport = 0L
            conn.inputStream.use { inp ->
                tmp.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 400) {
                            lastReport = now
                            val mb = done / 1048576
                            val t = if (total > 0) " / ${total / 1048576}" else ""
                            onProgress("دانلود فایل ${i + 1} از ${files.size}: $mb$t مگابایت")
                        }
                    }
                }
            }
            if (!tmp.renameTo(out)) throw RuntimeException("rename failed: ${f.name}")
        }
    }
}
