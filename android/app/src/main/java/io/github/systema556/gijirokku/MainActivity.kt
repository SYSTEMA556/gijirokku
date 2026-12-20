package io.github.systema556.gijirokku

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var text: TextView
    private lateinit var scroll: ScrollView
    private lateinit var startButton: Button
    private lateinit var prefs: SharedPreferences

    private val main = Handler(Looper.getMainLooper())
    private var models: Models? = null
    private var recorder: Recorder? = null
    private var lastError: String? = null
    private val lines = mutableListOf<String>()
    private var logFile: File? = null   // 念のための控え。1 行ごとに書き足す

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startListening()
        else setStatus("マイクの許可がないため聞き取れません。スマホの設定 > アプリ > 議事録 > 権限 で許可してください。")
    }

    private val saveWord = registerForActivityResult(ActivityResultContracts.CreateDocument(Docx.MIME)) { uri ->
        if (uri != null) writeWord(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        text = findViewById(R.id.text)
        scroll = findViewById(R.id.scroll)
        startButton = findViewById(R.id.start)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)

        startButton.setOnClickListener { if (recorder == null) start() else stop() }
        findViewById<Button>(R.id.word).setOnClickListener { askWord() }
        findViewById<Button>(R.id.share).setOnClickListener { share() }
        findViewById<Button>(R.id.clear).setOnClickListener { clear() }
        findViewById<Button>(R.id.settings).setOnClickListener { showSettings() }

        thread(name = "load") {
            try {
                val m = Models(assets)
                main.post {
                    models = m
                    startButton.isEnabled = true
                    setStatus("準備ができました。「聞き取りを始める」を押してください。")
                }
            } catch (e: Throwable) {
                main.post { setStatus("音声認識モデルを読み込めませんでした: ${e.message ?: e}") }
            }
        }
    }

    override fun onDestroy() {
        recorder?.stop()
        super.onDestroy()
    }

    // ---------- 聞き取り ----------
    private fun start() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startListening()
        } else {
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startListening() {
        val m = models ?: return
        if (recorder != null) return
        val session = try {
            Session(assets, m, loadSettings()) { newLines -> main.post { addLines(newLines) } }
        } catch (e: Throwable) {
            setStatus("準備に失敗しました: ${e.message ?: e}")
            return
        }
        if (logFile == null) {
            val dir = getExternalFilesDir(null) ?: filesDir
            logFile = File(dir, "kiroku_${stamp("yyyyMMdd_HHmmss")}.txt")
        }
        lastError = null
        recorder = Recorder(
            session,
            onSilent = { main.post { setStatus("音が届いていません。マイクの許可と、他に録音しているアプリがないか確かめてください。") } },
            onError = { msg -> main.post { lastError = msg; setStatus(msg) } },
            onDone = { main.post { finished() } },
        ).also { it.start() }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startButton.text = "■ 止める"
        setStatus("聞き取り中です。この画面を開いたままにしてください。")
    }

    private fun stop() {
        recorder?.stop()
        startButton.isEnabled = false
        setStatus("最後のひと言を文字にしています…")
    }

    private fun finished() {
        recorder = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startButton.isEnabled = models != null
        startButton.text = if (lines.isEmpty()) "● 聞き取りを始める" else "● 続きを聞き取る"
        setStatus(lastError ?: "止めました。「Wordで保存」か「共有」で持ち出せます。")
    }

    private fun addLines(newLines: List<String>) {
        for (line in newLines) {
            if (line.isEmpty() && (lines.isEmpty() || lines.last().isEmpty())) continue
            lines.add(line)
            text.append(line + "\n")
            try {
                logFile?.appendText(line + "\n")
            } catch (_: Exception) {
            }
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- 持ち出す ----------
    private fun askWord() {
        if (lines.isEmpty()) return toast("まだ文字がありません")
        saveWord.launch("議事録_${stamp("yyyyMMdd_HHmm")}.docx")
    }

    private fun writeWord(uri: Uri) {
        try {
            val out = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("保存先を開けません")
            Docx.write(out, "議事録　${stamp("yyyy年M月d日 H:mm")}", lines.toList())
            toast("Word の文書を保存しました")
        } catch (e: Exception) {
            toast("保存できませんでした: ${e.message ?: e}")
        }
    }

    private fun share() {
        if (lines.isEmpty()) return toast("まだ文字がありません")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "議事録 ${stamp("yyyy/MM/dd HH:mm")}")
            putExtra(Intent.EXTRA_TEXT, lines.joinToString("\n"))
        }
        startActivity(Intent.createChooser(send, "議事録を送る"))
    }

    private fun clear() {
        if (recorder != null) return toast("先に「止める」を押してください")
        if (lines.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage("画面の文字を消して、新しい議事録を始めますか？\n（保存していない分は消えます）")
            .setPositiveButton("消して新しく") { _, _ ->
                lines.clear()
                text.text = ""
                logFile = null
                startButton.text = "● 聞き取りを始める"
                setStatus("新しい議事録です。「聞き取りを始める」を押してください。")
            }
            .setNegativeButton("やめる", null)
            .show()
    }

    // ---------- 設定 ----------
    private fun loadSettings() = Settings(
        sameVoice = prefs.getFloat("same_voice", 0.5f),
        silence = prefs.getFloat("silence", 0.6f),
        threshold = prefs.getFloat("threshold", 0.5f),
    )

    private class Slider(val key: String, val title: String, val help: String,
                         val min: Float, val max: Float, val step: Float, val unit: String)

    private val sliders = listOf(
        Slider("same_voice", "同じ人とみなす似かた",
            "同じ人なのに空行が入る → 下げる\n別の人なのに空行が入らない → 上げる", 0.3f, 0.8f, 0.05f, ""),
        Slider("silence", "改行までの間",
            "この秒数だけ黙ったら改行します", 0.3f, 2.0f, 0.1f, " 秒"),
        Slider("threshold", "声とみなす厳しさ",
            "雑音を拾うなら上げる", 0.3f, 0.8f, 0.05f, ""),
    )

    private fun showSettings() {
        val now = loadSettings()
        val current = mapOf("same_voice" to now.sameVoice, "silence" to now.silence, "threshold" to now.threshold)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val chosen = current.toMutableMap()
        for (s in sliders) {
            val label = TextView(this).apply { textSize = 16f; setPadding(0, pad, 0, 0) }
            val help = TextView(this).apply { text = s.help; textSize = 13f; setTextColor(0xFF666666.toInt()) }
            val steps = Math.round((s.max - s.min) / s.step)
            fun show(v: Float) { label.text = "${s.title}：${"%.2f".format(v).trimEnd('0').trimEnd('.')}${s.unit}" }
            val bar = SeekBar(this).apply {
                max = steps
                progress = Math.round((current.getValue(s.key) - s.min) / s.step).coerceIn(0, steps)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, p: Int, user: Boolean) {
                        val v = s.min + p * s.step
                        chosen[s.key] = v
                        show(v)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onStopTrackingTouch(bar: SeekBar) {}
                })
            }
            show(current.getValue(s.key))
            box.addView(label)
            box.addView(bar)
            box.addView(help)
        }
        AlertDialog.Builder(this)
            .setTitle("設定（次に「始める」を押したときから反映）")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                prefs.edit().apply { chosen.forEach { (k, v) -> putFloat(k, v) } }.apply()
            }
            .setNeutralButton("元に戻す") { _, _ -> prefs.edit().clear().apply() }
            .setNegativeButton("やめる", null)
            .show()
    }

    // ---------- 小物 ----------
    private fun setStatus(message: String) {
        status.text = message
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun stamp(pattern: String) = SimpleDateFormat(pattern, Locale.JAPAN).format(Date())
}
