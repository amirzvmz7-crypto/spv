package ir.persiantranscriber

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {

    private class Line(val spk: Int, var text: String)

    private val lines = ArrayList<Line>()
    private val ui = Handler(Looper.getMainLooper())
    private var engine: Engine? = null
    private var running = false
    private var busy = false
    private var thr = 0.55f
    private val colors = arrayOf("#1565C0", "#2E7D32", "#C62828", "#6A1B9A", "#EF6C00", "#00838F")

    private lateinit var status: TextView
    private lateinit var transcript: TextView
    private lateinit var scroll: ScrollView
    private lateinit var sens: TextView
    private lateinit var btnMain: Button

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun fa(s: String) = s.map {
        when {
            it in '0'..'9' -> '۰' + (it - '0')
            it == '.' -> '٫'
            else -> it
        }
    }.joinToString("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val pad = dp(12)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad + dp(16), pad, pad)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        status = TextView(this).apply { textSize = 14f; setTextColor(Color.DKGRAY) }
        transcript = TextView(this).apply {
            textSize = 18f
            textDirection = View.TEXT_DIRECTION_RTL
            setLineSpacing(0f, 1.3f)
            setTextIsSelectable(true)
        }
        scroll = ScrollView(this).apply { addView(transcript) }

        sens = TextView(this).apply { textSize = 13f }
        val seek = SeekBar(this).apply {
            max = 50
            progress = 25
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    thr = 0.30f + p / 100f
                    engine?.threshold = thr
                    sens.text = "حساسیت جداسازی گوینده: " +
                        fa(String.format(Locale.US, "%.2f", thr)) + "  (بالاتر = افراد بیشتر جدا می‌شوند)"
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        sens.text = "حساسیت جداسازی گوینده: ${fa("0.55")}  (بالاتر = افراد بیشتر جدا می‌شوند)"

        btnMain = Button(this).apply { setOnClickListener { onMain() } }
        val btnCopy = Button(this).apply { text = "کپی"; setOnClickListener { copyAll() } }
        val btnClear = Button(this).apply {
            text = "پاک کردن"
            setOnClickListener { lines.clear(); render() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val w = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(btnMain, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
        row.addView(btnCopy, w)
        row.addView(btnClear, LinearLayout.LayoutParams(w))

        root.addView(status)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(sens)
        root.addView(seek)
        root.addView(row)
        setContentView(root)

        refresh()
    }

    private fun refresh() {
        btnMain.isEnabled = !busy
        btnMain.text = when {
            !Models.ready(this) -> "دانلود مدل‌ها (فقط یک‌بار)"
            running -> "توقف"
            else -> "شروع"
        }
        if (!busy && !running) {
            status.text = if (Models.ready(this)) "آماده" else
                "برای اولین بار باید مدل‌ها (حدود ۴۰۰ مگابایت) دانلود شوند. بعد از آن برنامه کاملاً آفلاین کار می‌کند."
        }
    }

    private fun onMain() {
        if (busy) return
        when {
            !Models.ready(this) -> downloadModels()
            engine == null -> loadEngine()
            running -> stopRec()
            else -> startRec()
        }
    }

    private fun downloadModels() {
        busy = true
        refresh()
        Thread {
            try {
                Models.download(this) { m -> ui.post { status.text = m } }
                ui.post { busy = false; refresh(); loadEngine() }
            } catch (t: Throwable) {
                ui.post { busy = false; refresh(); status.text = "خطا در دانلود: ${t.message}" }
            }
        }.start()
    }

    private fun loadEngine() {
        busy = true
        refresh()
        status.text = "در حال بارگذاری مدل‌ها… (چند ثانیه)"
        Thread {
            try {
                val e = Engine(Models.dir(this))
                e.threshold = thr
                engine = e
                ui.post { busy = false; refresh(); startRec() }
            } catch (t: Throwable) {
                ui.post { busy = false; refresh(); status.text = "خطا در بارگذاری مدل: ${t.message}" }
            }
        }.start()
    }

    private fun startRec() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        val e = engine ?: return
        running = true
        refresh()
        e.start(
            onLine = { spk, text -> ui.post { addLine(spk, text) } },
            onState = { s -> ui.post { status.text = s } },
            onStopped = { ui.post { running = false; busy = false; refresh() } }
        )
    }

    private fun stopRec() {
        busy = true
        refresh()
        status.text = "در حال اتمام پردازش…"
        engine?.stop()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) startRec()
        else status.text = "برای کار کردن برنامه دسترسی به میکروفون لازم است."
    }

    private fun addLine(spk: Int, text: String) {
        val l = lines.lastOrNull()
        if (l != null && l.spk == spk) l.text = l.text + " " + text else lines.add(Line(spk, text))
        render()
    }

    private fun render() {
        val sb = SpannableStringBuilder()
        for (l in lines) {
            val start = sb.length
            sb.append("نفر ${fa((l.spk + 1).toString())}: ")
            sb.setSpan(ForegroundColorSpan(Color.parseColor(colors[l.spk % colors.size])),
                start, sb.length, 0)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, 0)
            sb.append(l.text).append("\n\n")
        }
        transcript.text = sb
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyAll() {
        val plain = lines.joinToString("\n\n") { "نفر ${fa((it.spk + 1).toString())}: ${it.text}" }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("transcript", plain))
        Toast.makeText(this, "کپی شد", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        engine?.let { e -> Thread { e.release() }.start() }
    }
}
