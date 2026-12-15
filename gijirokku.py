"""マイクの声を文字にして、Word に書き足していく試作品。

流れ:  マイク → 無音で切り分け(VAD) → 話し手の変わり目を探す → 音声認識 → 画面と Word
話し手が変わったら空行を入れます（誰なのかは特定しません）。
音声はこの PC の中だけで処理し、録音も残しません。

  python gijirokku.py              画面と Word に出す
  python gijirokku.py --no-word    画面だけに出す
  python gijirokku.py --list       マイクの一覧を見る
  python gijirokku.py --mic 3      3 番のマイクを使う
"""
import argparse
import configparser
import os
import queue
import sys
import threading
import time
import wave
from datetime import datetime
from pathlib import Path

import numpy as np
import sherpa_onnx

RATE = 16000      # 音声認識モデルが求めるサンプリング周波数
BLOCK = 512       # VAD に一度に渡す長さ（約 0.03 秒）

# モデルの置き場所。インストール版では exe と一緒に入っている
APP_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
INSTALLED = getattr(sys, "frozen", False)
# 設定と、Word に入らなかった文の置き場所（クラウド同期されない場所を選んでいる）
DATA_DIR = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "gijirokku"

# ---- 既定値。settings.ini に書いた値があれば、そちらを使う ----
SILENCE = 0.6     # この秒数だけ黙ったら「一区切り」とみなす
MAX_SPEECH = 15   # 話し続けても、この秒数を目安に区切る
THRESHOLD = 0.5   # 声とみなす厳しさ(0〜1)
SAME_VOICE = 0.5  # 声の似ている度合いがこれ以上なら同じ人とみなす(0〜1)
MIN_VOICE = 1.0   # この秒数より短い声は、話し手を判定しない（「はい」だけ、など）

SETTINGS_TEXT = """\
; 数字を変えて保存し、ソフトを起動し直すと反映されます。
; おかしくなったら、このファイルを消せば元に戻ります。
[settings]

; 使うマイクの番号（「マイクの一覧」で調べる）。空なら Windows の既定のマイク
mic =

; 声の似ている度合いがこれ以上なら同じ人とみなす(0〜1)
;   同じ人なのに空行が入る → 下げる(0.4 など)
;   別の人なのに空行が入らない → 上げる(0.6 など)
same_voice = 0.5

; この秒数だけ黙ったら改行する
silence = 0.6

; 声とみなす厳しさ(0〜1)。雑音を拾うなら上げる
threshold = 0.5
"""


def load_settings():
    """settings.ini を読み、マイクの番号を返す（指定がなければ None）。"""
    global SILENCE, THRESHOLD, SAME_VOICE
    path = DATA_DIR / "settings.ini"
    try:
        if not path.exists():
            DATA_DIR.mkdir(parents=True, exist_ok=True)
            path.write_text(SETTINGS_TEXT, encoding="utf-8-sig")
        ini = configparser.ConfigParser()
        ini.read(path, encoding="utf-8-sig")
        c = ini["settings"]
        same, silence, threshold = (c.getfloat("same_voice", SAME_VOICE),
                                    c.getfloat("silence", SILENCE),
                                    c.getfloat("threshold", THRESHOLD))
        mic = c.get("mic", "").strip()
        mic = int(mic) if mic else None
        if not (0 <= same <= 1 and 0 < threshold < 1 and 0 < silence <= 10):
            raise ValueError("範囲の外の数字があります")
    except (OSError, ValueError, KeyError, configparser.Error) as e:
        print(f"settings.ini を読めないため、既定の設定で動きます（{e}）")
        return None
    SAME_VOICE, SILENCE, THRESHOLD = same, silence, threshold
    return mic


# ---------- 1. 声を受け取る ----------
def mic_blocks(mic, stop):
    """マイクの音を少しずつ渡す。stop が立ったら終わる。"""
    import sounddevice as sd

    box = queue.Queue()   # 認識中に届いた音も、ここに溜まるので失われない

    def on_audio(data, frames, time_info, status):
        if status:
            print(f"  (マイクの警告: {status})")
        box.put(data[:, 0].copy())

    heard = False
    started = time.time()
    with sd.InputStream(samplerate=RATE, channels=1, dtype="float32",
                        blocksize=BLOCK, device=mic, callback=on_audio):
        print("\n聞き取り中です。話してください。【Enter キーで終了】\n")
        while not stop.is_set():
            try:
                block = box.get(timeout=0.3)
            except queue.Empty:
                continue
            if not heard:
                if np.abs(block).max() > 0.0005:
                    heard = True
                elif time.time() - started > 5:
                    heard = True   # 警告は一度だけ
                    print("  (音がまったく届いていません。マイクのミュートと、"
                          "Windows の設定 > プライバシー > マイク を確認してください)")
            yield block
    while not box.empty():
        yield box.get()


def wav_blocks(path):
    """動作確認用。16kHz・モノラル・16bit の WAV をマイク代わりにする。"""
    with wave.open(path) as w:
        if (w.getframerate(), w.getnchannels(), w.getsampwidth()) != (RATE, 1, 2):
            raise SystemExit("WAV は 16kHz・モノラル・16bit にしてください。")
        audio = np.frombuffer(w.readframes(w.getnframes()), np.int16)
    audio = audio.astype(np.float32) / 32768
    for i in range(0, len(audio), BLOCK):
        yield audio[i:i + BLOCK]


# ---------- 2. 息継ぎごとに切り分ける ----------
def make_vad():
    config = sherpa_onnx.VadModelConfig()
    config.silero_vad.model = "models/silero_vad.onnx"
    config.silero_vad.threshold = THRESHOLD
    config.silero_vad.min_silence_duration = SILENCE
    config.silero_vad.min_speech_duration = 0.25
    config.silero_vad.max_speech_duration = MAX_SPEECH
    config.silero_vad.window_size = BLOCK
    config.sample_rate = RATE
    return sherpa_onnx.VoiceActivityDetector(config, buffer_size_in_seconds=120)


def split_speech(blocks, vad):
    """音の流れから、ひと区切りの発言だけを取り出す。"""
    rest = np.zeros(0, np.float32)
    for block in blocks:
        rest = np.concatenate([rest, block])
        while len(rest) >= BLOCK:
            vad.accept_waveform(rest[:BLOCK])
            rest = rest[BLOCK:]
        while not vad.empty():
            speech = np.array(vad.front.samples, np.float32)
            vad.pop()
            yield speech
    vad.flush()           # 終了時、話しかけの分も捨てずに取り出す
    while not vad.empty():
        speech = np.array(vad.front.samples, np.float32)
        vad.pop()
        yield speech


# ---------- 3. 話し手の変わり目を探す ----------
class SpeakerWatcher:
    """声の特徴を数値の並び（声紋のようなもの）にして、前の人と同じかを比べる。

    数値はメモリの中だけで使い、終了すると消えます。
    """

    def __init__(self):
        voice = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model="models/speaker.onnx", num_threads=2)
        self.extractor = sherpa_onnx.SpeakerEmbeddingExtractor(voice)
        self.splitter = sherpa_onnx.OfflineSpeakerDiarization(
            sherpa_onnx.OfflineSpeakerDiarizationConfig(
                segmentation=sherpa_onnx.OfflineSpeakerSegmentationModelConfig(
                    pyannote=sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(
                        model="models/segmentation.onnx"),
                    num_threads=2),
                embedding=voice,
                clustering=sherpa_onnx.FastClusteringConfig(
                    num_clusters=-1, threshold=1 - SAME_VOICE)))
        self.voices = []      # これまでに出てきた声の特徴（1 人につき 1 つ）
        self.last = None      # 直前に話していた人が self.voices の何番目か

    def split(self, speech):
        """ひと区切りの中で話し手が入れ替わっていたら、そこで分ける。"""
        if len(speech) < RATE * MIN_VOICE * 2:
            return [speech]
        turns = []            # [開始, 終了, 仮の番号]
        for t in self.splitter.process(speech).sort_by_start_time():
            if t.end - t.start < MIN_VOICE:
                continue      # 短い相づちでは分けない
            if turns and turns[-1][2] == t.speaker:
                turns[-1][1] = t.end
            else:
                turns.append([t.start, t.end, t.speaker])
        cuts = [int((a[1] + b[0]) / 2 * RATE) for a, b in zip(turns, turns[1:])]
        edges = [0] + sorted(cuts) + [len(speech)]
        return [speech[a:b] for a, b in zip(edges, edges[1:]) if b > a]

    def changed(self, speech):
        """直前の人と違う声なら True。"""
        if len(speech) < RATE * MIN_VOICE:
            return False
        stream = self.extractor.create_stream()
        stream.accept_waveform(RATE, speech)
        stream.input_finished()
        voice = np.array(self.extractor.compute(stream))
        voice /= np.linalg.norm(voice)

        # 知っている声の中から、いちばん似ている人を探す
        scores = [float(voice @ v) / np.linalg.norm(v) for v in self.voices]
        if scores and max(scores) >= SAME_VOICE:
            who = int(np.argmax(scores))
            self.voices[who] = self.voices[who] + voice   # 聞くほど特徴が安定する
        else:
            who = len(self.voices)
            self.voices.append(voice)
        changed = self.last is not None and who != self.last
        self.last = who
        return changed


# ---------- 4. 声を文字にする ----------
def make_recognizer():
    return sherpa_onnx.OfflineRecognizer.from_transducer(
        encoder="models/encoder.int8.onnx",
        decoder="models/decoder.onnx",
        joiner="models/joiner.int8.onnx",
        tokens="models/tokens.txt",
        num_threads=min(4, os.cpu_count() or 1),
    )


PAD = np.zeros(int(RATE * 0.5), np.float32)   # 前後の余白。端の言葉の欠けを防ぐ


def to_text(recognizer, speech):
    stream = recognizer.create_stream()
    stream.accept_waveform(RATE, np.concatenate([PAD, speech, PAD]))
    recognizer.decode_stream(stream)
    return stream.result.text.strip()


# ---------- 5. Word に書く ----------
class WordWriter:
    """新しい文書を 1 つ作り、その末尾に書き足す。開いている他の文書には触れない。"""

    def __init__(self):
        self.waiting = []     # まだ Word に入っていない文
        self.warned = False
        self.doc = None
        try:
            import win32com.client
            word = win32com.client.Dispatch("Word.Application")
            word.Visible = True
            self.doc = word.Documents.Add()
        except Exception as e:
            print(f"Word を開けませんでした（{e}）。画面に出し、最後に txt で保存します。")

    def write(self, text):
        self.waiting.append(text)
        self.push()

    def push(self):
        # Word は操作中やダイアログ表示中だと断ってくるので、
        # 失敗した文は残しておき、次の機会に順番どおり入れ直す。
        while self.waiting and self.doc is not None:
            try:
                self.doc.Content.InsertAfter(self.waiting[0] + "\r")
            except Exception:
                if not self.warned:
                    print("  (Word が応答しません。文は取っておき、後で入れます)")
                    self.warned = True
                return
            self.waiting.pop(0)
            self.warned = False

    def close(self):
        for _ in range(10):
            self.push()
            if not self.waiting or self.doc is None:
                break
            time.sleep(0.5)
        if self.waiting:
            DATA_DIR.mkdir(parents=True, exist_ok=True)
            path = DATA_DIR / f"kiroku_{datetime.now():%Y%m%d_%H%M%S}.txt"
            path.write_text("\n".join(self.waiting) + "\n", encoding="utf-8-sig")
            print(f"\nWord に入らなかった文を保存しました: {path}")
        elif self.doc is not None:
            print("\nWord の文書はまだ保存されていません。Word で名前を付けて保存してください。")


# ---------- 全体をつなぐ ----------
def run():
    """本体。Enter キーを待つ係（スレッド）を使ったら、それを返す。"""
    p = argparse.ArgumentParser()
    p.add_argument("--no-word", action="store_true", help="画面だけに出す")
    p.add_argument("--list", action="store_true", help="マイクの一覧を見る")
    p.add_argument("--mic", type=int, help="使うマイクの番号")
    p.add_argument("--wav", help="マイクの代わりに使う WAV（動作確認用）")
    args = p.parse_args()

    if args.wav:
        args.wav = str(Path(args.wav).resolve())
    # 日本語を含むフォルダーでもモデルを読めるよう、相対パスで扱う
    os.chdir(APP_DIR)

    if args.list:
        import sounddevice as sd
        for i, d in enumerate(sd.query_devices()):
            if d["max_input_channels"] > 0:
                api = sd.query_hostapis(d["hostapi"])["name"]
                print(f"{i:3}  {d['name']}  [{api}]")
        return

    if not all(Path("models", f).exists() for f in ("tokens.txt", "speaker.onnx")):
        raise SystemExit("モデルが足りません。python setup_models.py を実行してください。")

    mic = load_settings()
    if args.mic is not None:
        mic = args.mic

    print("準備中です（数秒かかります）...")
    recognizer = make_recognizer()
    vad = make_vad()
    speakers = SpeakerWatcher()
    word = None if args.no_word else WordWriter()

    stop = threading.Event()
    enter = None
    if args.wav:
        blocks = wav_blocks(args.wav)
    else:
        blocks = mic_blocks(mic, stop)
        enter = threading.Thread(target=lambda: (os.read(0, 100), stop.set()),
                                 daemon=True)
        enter.start()

    try:
        for speech in split_speech(blocks, vad):
            for part in speakers.split(speech):
                text = to_text(recognizer, part)
                if not text:
                    continue
                lines = ["", text] if speakers.changed(part) else [text]
                for line in lines:
                    print(line, flush=True)
                    if word:
                        word.write(line)
    except KeyboardInterrupt:
        pass
    except Exception as e:
        print(f"\nエラーで止まりました: {e}")
        print("マイクが原因なら「マイクの一覧」で番号を調べ、設定の mic に書いてください。")
    finally:
        if word:
            word.close()
    return enter


def main():
    if sys.stdout and not sys.stdout.isatty():
        sys.stdout.reconfigure(encoding="utf-8")
    enter = None
    try:
        enter = run()
    except SystemExit as e:
        if not isinstance(e.code, str):
            raise            # --help など
        print(e.code)
        if not INSTALLED:
            sys.exit(1)
    except Exception as e:
        print(f"\nエラーで止まりました: {e}")
        if not INSTALLED or "--wav" in sys.argv:
            sys.exit(1)
    # インストール版は、黒い画面がすぐ閉じてメッセージを読めなくなるのを防ぐ
    if INSTALLED and "--wav" not in sys.argv:
        print("\nEnter キーを押すと、この画面を閉じます。")
        if enter and enter.is_alive():
            enter.join()     # まだ Enter を待っている係がいるので、それに任せる
        else:
            os.read(0, 100)


if __name__ == "__main__":
    main()
