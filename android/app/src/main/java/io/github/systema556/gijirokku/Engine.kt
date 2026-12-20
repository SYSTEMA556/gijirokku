package io.github.systema556.gijirokku

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sqrt

// 流れは Windows 版（gijirokku.py）と同じ:
//   マイク → 無音で切り分け(VAD) → 話し手の変わり目を探す → 音声認識 → 画面
// 音声はスマホの中だけで処理し、録音は残しません。

const val RATE = 16000      // 音声認識モデルが求めるサンプリング周波数
const val BLOCK = 512       // VAD に一度に渡す長さ（約 0.03 秒）
const val MAX_SPEECH = 15f  // 話し続けても、この秒数を目安に区切る
const val MIN_VOICE = 1.0f  // この秒数より短い声は、話し手を判定しない

/** 画面の「設定」で変えられる値。意味は Windows 版の settings.ini と同じ。 */
data class Settings(
    val sameVoice: Float = 0.5f,  // 声の似ている度合いがこれ以上なら同じ人
    val silence: Float = 0.6f,    // この秒数だけ黙ったら改行
    val threshold: Float = 0.5f,  // 声とみなす厳しさ
)

/** 重いモデル。アプリの起動時に一度だけ読み込む。 */
class Models(am: AssetManager) {
    val recognizer = OfflineRecognizer(
        am,
        OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = "models/encoder.int8.onnx",
                    decoder = "models/decoder.onnx",
                    joiner = "models/joiner.int8.onnx",
                ),
                tokens = "models/tokens.txt",
                numThreads = 4,
            ),
            decodingMethod = "greedy_search",
        ),
    )
    val voiceConfig = SpeakerEmbeddingExtractorConfig(model = "models/speaker.onnx", numThreads = 2)
    val extractor = SpeakerEmbeddingExtractor(am, voiceConfig)
}

/** 「始める」から「止める」までの 1 回分。声の特徴はメモリの中だけで使い、終われば消える。 */
class Session(
    am: AssetManager,
    private val models: Models,
    private val s: Settings,
    private val out: (List<String>) -> Unit,
) {
    private class Turn(val start: Float, var end: Float, val speaker: Int)

    private val vad = Vad(
        am,
        VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "models/silero_vad.onnx",
                threshold = s.threshold,
                minSilenceDuration = s.silence,
                minSpeechDuration = 0.25f,
                windowSize = BLOCK,
                maxSpeechDuration = MAX_SPEECH,
            ),
            sampleRate = RATE,
            numThreads = 1,
        ),
    )
    private val splitter = OfflineSpeakerDiarization(
        am,
        OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = "models/segmentation.onnx"),
                numThreads = 2,
            ),
            embedding = models.voiceConfig,
            clustering = FastClusteringConfig(numClusters = -1, threshold = 1f - s.sameVoice),
        ),
    )
    private val voices = mutableListOf<FloatArray>()  // これまでの声の特徴（1 人につき 1 つ）
    private var last = -1                             // 直前に話していた人の番号
    private var rest = FloatArray(0)
    private val pad = FloatArray(RATE / 2)            // 前後の余白。端の言葉の欠けを防ぐ

    fun accept(block: FloatArray) {
        rest += block
        var i = 0
        while (rest.size - i >= BLOCK) {
            vad.acceptWaveform(rest.copyOfRange(i, i + BLOCK))
            i += BLOCK
        }
        rest = rest.copyOfRange(i, rest.size)
        drain()
    }

    /** 止めたとき、話しかけの分も捨てずに文字にする。 */
    fun finish() {
        vad.flush()
        drain()
        vad.release()
        splitter.release()
    }

    private fun drain() {
        while (!vad.empty()) {
            val speech = vad.front().samples
            vad.pop()
            for (part in split(speech)) {
                val text = toText(part)
                if (text.isEmpty()) continue
                out(if (changed(part)) listOf("", text) else listOf(text))
            }
        }
    }

    /** ひと区切りの中で話し手が入れ替わっていたら、そこで分ける。 */
    private fun split(speech: FloatArray): List<FloatArray> {
        if (speech.size < RATE * MIN_VOICE * 2) return listOf(speech)
        val turns = mutableListOf<Turn>()
        for (t in splitter.process(speech).sortedBy { it.start }) {
            if (t.end - t.start < MIN_VOICE) continue   // 短い相づちでは分けない
            val prev = turns.lastOrNull()
            if (prev != null && prev.speaker == t.speaker) prev.end = t.end
            else turns.add(Turn(t.start, t.end, t.speaker))
        }
        val cuts = turns.zipWithNext { a, b -> ((a.end + b.start) / 2 * RATE).toInt().coerceIn(0, speech.size) }
        val edges = listOf(0) + cuts.sorted() + listOf(speech.size)
        return edges.zipWithNext().filter { (a, b) -> b > a }.map { (a, b) -> speech.copyOfRange(a, b) }
    }

    private fun toText(speech: FloatArray): String {
        val stream = models.recognizer.createStream()
        try {
            stream.acceptWaveform(pad + speech + pad, RATE)
            models.recognizer.decode(stream)
            return models.recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    /** 直前の人と違う声なら true。 */
    private fun changed(speech: FloatArray): Boolean {
        if (speech.size < RATE * MIN_VOICE) return false
        val stream = models.extractor.createStream()
        val voice = try {
            stream.acceptWaveform(speech, RATE)
            stream.inputFinished()
            unit(models.extractor.compute(stream))
        } finally {
            stream.release()
        }
        // 知っている声の中から、いちばん似ている人を探す
        var who = -1
        var best = -1f
        voices.forEachIndexed { i, v ->
            val score = dot(voice, v) / norm(v)
            if (score > best) { best = score; who = i }
        }
        if (who >= 0 && best >= s.sameVoice) {
            voices[who] = FloatArray(voice.size) { voices[who][it] + voice[it] }  // 聞くほど安定する
        } else {
            who = voices.size
            voices.add(voice)
        }
        val result = last >= 0 && who != last
        last = who
        return result
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var x = 0f
        for (i in a.indices) x += a[i] * b[i]
        return x
    }

    private fun norm(a: FloatArray) = sqrt(dot(a, a)).coerceAtLeast(1e-9f)

    private fun unit(a: FloatArray): FloatArray {
        val n = norm(a)
        return FloatArray(a.size) { a[it] / n }
    }
}

/** マイクの係と、文字にする係。認識中に届いた音も queue に溜まるので失われない。 */
class Recorder(
    private val session: Session,
    private val onSilent: () -> Unit,
    private val onError: (String) -> Unit,
    private val onDone: () -> Unit,
) {
    private val queue = LinkedBlockingQueue<FloatArray>()
    @Volatile private var running = true

    fun start() {
        thread(name = "mic") { record() }
        thread(name = "work") { work() }
    }

    fun stop() {
        running = false
    }

    @SuppressLint("MissingPermission")  // 呼ぶ前に MainActivity で許可を確かめている
    private fun record() {
        var rec: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, RATE * 2))
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                onError("マイクを開けませんでした。他のアプリが使っていないか確かめてください。")
                return
            }
            rec.startRecording()
            val buf = ShortArray(BLOCK)
            val started = System.currentTimeMillis()
            var heard = false
            while (running) {
                val n = rec.read(buf, 0, BLOCK)
                if (n < 0) {
                    onError("マイクから読めなくなりました（$n）")
                    break
                }
                if (n == 0) continue
                val block = FloatArray(n) { buf[it] / 32768f }
                if (!heard) {
                    if (block.any { abs(it) > 0.0005f }) heard = true
                    else if (System.currentTimeMillis() - started > 5000) {
                        heard = true   // 知らせるのは一度だけ
                        onSilent()
                    }
                }
                queue.put(block)
            }
        } catch (e: Exception) {
            onError("マイクのエラー: ${e.message ?: e}")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            queue.put(END)
        }
    }

    private fun work() {
        try {
            while (true) {
                val block = queue.take()
                if (block === END) break
                session.accept(block)
            }
            session.finish()
        } catch (e: Throwable) {
            running = false
            onError("文字にする途中のエラー: ${e.message ?: e}")
        } finally {
            onDone()
        }
    }

    private companion object {
        val END = FloatArray(0)
    }
}
