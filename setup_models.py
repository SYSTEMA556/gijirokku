"""音声認識モデルを models フォルダーに用意する（最初の一度だけ）。"""
import hashlib
import os
import shutil
import sys
import tarfile
import urllib.request
from pathlib import Path

BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
NAME = "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01"
TAR_SHA = "e0981d0d5d7b446d41010831b59091ebf57d2aa7b79980f67ca37af460b5842d"
VAD_SHA = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
SPEAKER_URL = ("https://github.com/k2-fsa/sherpa-onnx/releases/download/"
               "speaker-recongition-models/nemo_en_titanet_small.onnx")
SPEAKER_SHA = "ad4a1802485d8b34c722d2a9d04249662f2ece5d28a7a039063ca22f515a789e"
SEG_NAME = "sherpa-onnx-pyannote-segmentation-3-0"
SEG_URL = ("https://github.com/k2-fsa/sherpa-onnx/releases/download/"
           "speaker-segmentation-models/" + SEG_NAME + ".tar.bz2")
SEG_SHA = "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488"
WANTED = {   # 圧縮ファイルの中の名前 → 保存する名前（tokens.txt は完了の印なので最後）
    "encoder-epoch-99-avg-1.int8.onnx": "encoder.int8.onnx",
    "decoder-epoch-99-avg-1.onnx": "decoder.onnx",
    "joiner-epoch-99-avg-1.int8.onnx": "joiner.int8.onnx",
    "tokens.txt": "tokens.txt",
}


def download(url, path, sha):
    digest, done, shown = hashlib.sha256(), 0, -1
    with urllib.request.urlopen(url, timeout=60) as r, open(path, "wb") as f:
        total = int(r.headers.get("Content-Length") or 0)
        while chunk := r.read(1 << 20):
            f.write(chunk)
            digest.update(chunk)
            done += len(chunk)
            percent = done * 100 // total if total else 0
            if percent != shown:
                shown = percent
                print(f"\r  {percent}%  ({done >> 20} MB)", end="", flush=True)
    print()
    if digest.hexdigest() != sha:
        path.unlink()
        raise SystemExit("ダウンロードしたファイルが想定と違います。もう一度お試しください。")


def get_speech_models(models):
    if (models / "tokens.txt").exists():
        print("音声認識モデルは準備済みです。")
        return
    print("音声の切り分けモデルを取得中...")
    download(BASE + "silero_vad.onnx", models / "silero_vad.onnx", VAD_SHA)
    print("日本語の音声認識モデルを取得中（約 680MB）...")
    archive = models / "download.tar.bz2"
    download(BASE + NAME + ".tar.bz2", archive, TAR_SHA)
    print("展開中（1〜3 分ほどかかります）...")
    extract(archive, NAME, WANTED, models)


def get_speaker_models(models):
    if (models / "speaker.onnx").exists():
        print("話し手の見分けモデルは準備済みです。")
        return
    print("話し手の見分けモデルを取得中（約 45MB）...")
    archive = models / "download.tar.bz2"
    download(SEG_URL, archive, SEG_SHA)
    extract(archive, SEG_NAME, {"model.onnx": "segmentation.onnx"}, models)
    part = models / "speaker.part"
    download(SPEAKER_URL, part, SPEAKER_SHA)
    part.replace(models / "speaker.onnx")


def extract(archive, folder, wanted, models):
    with tarfile.open(archive, "r:bz2") as tar:
        for src, dst in wanted.items():
            with tar.extractfile(f"{folder}/{src}") as r, open(models / dst, "wb") as w:
                shutil.copyfileobj(r, w)
    archive.unlink()


def main():
    os.chdir(Path(__file__).resolve().parent)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    models = Path("models")
    models.mkdir(exist_ok=True)
    get_speech_models(models)
    get_speaker_models(models)
    print("モデルの準備ができました。")


if __name__ == "__main__":
    main()
