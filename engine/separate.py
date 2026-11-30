"""独立的声乐分离工具：把一首歌拆成人声 / 伴奏 / 单个乐器（音频文件，不是 MIDI）。

用法：
    python separate.py --input song.mp3 --out 输出目录 --ffmpeg ffmpeg.exe
                       [--what vocals|instrumental|both]      # 人声 / 伴奏 / 两者
                       [--stems vocals,drums,bass,...]        # 单独挑乐器（多选）
                       [--model htdemucs|htdemucs_6s]         # 默认 htdemucs（4 声部，快）
                       [--format wav|mp3|flac]

输出：
    <名字>_人声.<ext>
    <名字>_伴奏.<ext>       除人声外所有声部相加
    <名字>_鼓.<ext> 等      单独乐器的
进度用 ##PROGRESS 百分比 说明 打到 stdout，失败用 ##ERROR。
"""
import argparse
import json
import os
import subprocess
import sys
import time

ENGINE_ROOT = os.path.dirname(os.path.abspath(__file__))
# 权重就在 engine/models/torch 下，不设这个 Demucs 会去用户目录找、然后联网下载
os.environ.setdefault("TORCH_HOME", os.path.join(ENGINE_ROOT, "models", "torch"))
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("PYTHONWARNINGS", "ignore")

STEM_LABEL = {
    "vocals": "人声", "instrumental": "伴奏", "drums": "鼓", "bass": "贝斯",
    "guitar": "吉他", "piano": "钢琴", "other": "其他",
}
VOCAL_STEM = "vocals"
# htdemucs（4 声部）里没有吉他和钢琴，要这两个才升到 6s
SIX_STEM_ONLY = ("guitar", "piano")
DEMUCS_CHECKPOINTS = ("5c90dfd2-34c22ccb.th", "955717e8-8726e21a.th",
                      "f7e0c4bc-ba3fe64a.th", "d12395a8-e57c48e6.th")


def log(message):
    print("##LOG " + str(message), flush=True)


def progress(percent, message):
    print("##PROGRESS %d %s" % (int(percent), message), flush=True)


def fail(message):
    print("##ERROR " + str(message), flush=True)
    raise SystemExit(1)


def ensure_weights():
    torch_home = os.environ.get("TORCH_HOME", "")
    for folder in (os.path.join(torch_home, "hub", "checkpoints"), torch_home):
        if folder and os.path.isdir(folder):
            for name in DEMUCS_CHECKPOINTS:
                if os.path.isfile(os.path.join(folder, name)):
                    return os.path.join(folder, name)
    fail("找不到 Demucs 权重（应为 models/torch/hub/checkpoints/*.th），完整安装包自带该文件")


def decode(source, target, ffmpeg):
    """统一转成 44.1 kHz 立体声 wav 再分离，避免各种容器格式读不了。"""
    command = [ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-i", source,
               "-ac", "2", "-ar", "44100", "-vn", target]
    subprocess.run(command, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)


def write_audio(path, samples, samplerate, ffmpeg, fmt):
    """先写 wav，需要 mp3/flac 就再让 ffmpeg 转一道。"""
    import soundfile as sf

    wav_path = path if fmt == "wav" else path + ".tmp.wav"
    data = samples.detach().cpu().numpy() if hasattr(samples, "detach") else samples
    if data.ndim == 3:
        data = data[0]
    sf.write(wav_path, data.T, samplerate, subtype="PCM_24" if fmt != "mp3" else "PCM_16")
    if fmt == "wav":
        return wav_path
    codec = []
    if fmt == "mp3":
        codec = ["-c:a", "libmp3lame", "-b:a", "320k"]
    elif fmt == "flac":
        codec = ["-c:a", "flac"]
    command = [ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-i", wav_path] + codec + [path]
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    try:
        os.remove(wav_path)
    except OSError:
        pass
    return path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--what", default="both", help="vocals / instrumental / both")
    parser.add_argument("--stems", default="", help="单独导出这些声部，逗号分隔（多选）")
    parser.add_argument("--model", default="htdemucs", help="htdemucs（快）或 htdemucs_6s（全）")
    parser.add_argument("--format", default="wav", help="wav / mp3 / flac")
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--device", default="cpu")
    parser.add_argument("--merge", action="store_true",
                        help="把 --stems 选中的声部合成一个文件，而不是各出一个")
    parser.add_argument("--manifest", default="")
    args = parser.parse_args()

    started = time.time()
    if not os.path.isfile(args.input):
        fail("找不到输入文件：" + args.input)
    fmt = str(args.format).lower().lstrip(".")
    if fmt not in ("wav", "mp3", "flac"):
        fmt = "wav"

    picked = [item.strip().lower() for item in str(args.stems).split(",") if item.strip()]
    what = args.what if args.what in ("vocals", "instrumental", "both") else "both"
    if picked:
        what = "picked"
    need_six = any(item in SIX_STEM_ONLY for item in picked)
    model = "htdemucs_6s" if (need_six or args.model == "htdemucs_6s") else "htdemucs"

    os.makedirs(args.out, exist_ok=True)
    work = os.path.join(args.out, "_separation")
    os.makedirs(work, exist_ok=True)
    wav = os.path.join(work, "source.wav")

    ensure_weights()
    progress(4, "解码音频…")
    decode(args.input, wav, args.ffmpeg)
    if not os.path.isfile(wav):
        fail("这不是音频文件（或编码不认识），换一个音频再试")

    progress(10, "加载分离模型（Demucs %s）…" % model)
    from demucs.api import Separator

    separator = Separator(model=model, device=args.device, progress=False)

    progress(20, "分离声部…")
    origin, stems = separator.separate_audio_file(wav)

    base = os.path.splitext(os.path.basename(args.input))[0]
    samplerate = separator.samplerate
    written = {}

    if what == "picked" and args.merge:
        # 只出一份：把选中的声部相加
        mixed = None
        used = []
        for name in picked:
            if name == "instrumental":
                for stem_name, audio in stems.items():
                    if stem_name == VOCAL_STEM:
                        continue
                    mixed = audio.clone() if mixed is None else mixed + audio
                used.append("instrumental")
            elif name in stems:
                mixed = stems[name].clone() if mixed is None else mixed + stems[name]
                used.append(name)
            elif name in ("guitar", "piano"):
                log("%s：这个模型没有分出该声部，跳过" % STEM_LABEL.get(name, name))
        if mixed is None:
            fail("没有可合并的声部")
        target = os.path.join(args.out, "%s_自选乐器.%s" % (base, fmt))
        write_audio(target, mixed, samplerate, args.ffmpeg, fmt)
        written["自选乐器"] = target
        log("合并：" + " + ".join(STEM_LABEL.get(name, name) for name in used))
        progress(90, "写出合并文件")

    tasks = []
    if what == "picked" and not args.merge:
        for name in picked:
            if name == "instrumental":
                backing = None
                for stem_name, audio in stems.items():
                    if stem_name == VOCAL_STEM:
                        continue
                    backing = audio.clone() if backing is None else backing + audio
                tasks.append(("instrumental", backing))
            elif name in stems:
                tasks.append((name, stems[name]))
            elif name in ("guitar", "piano"):
                log("%s：这个模型没有分出该声部，跳过" % STEM_LABEL.get(name, name))
    else:
        if what in ("vocals", "both"):
            tasks.append(("vocals", stems.get(VOCAL_STEM)))
        if what in ("instrumental", "both"):
            backing = None
            for name, audio in stems.items():
                if name == VOCAL_STEM:
                    continue
                backing = audio.clone() if backing is None else backing + audio
            tasks.append(("instrumental", backing))

    total = max(1, len(tasks))
    for index, (name, audio) in enumerate(tasks):
        if audio is None:
            continue
        label = STEM_LABEL.get(name, name)
        target = os.path.join(args.out, "%s_%s.%s" % (base, label, fmt))
        write_audio(target, audio, samplerate, args.ffmpeg, fmt)
        written[name] = target
        progress(20 + 70 * (index + 1) / total, "写出" + label)

    try:
        os.remove(os.path.join(work, "source.wav"))
    except OSError:
        pass
    try:
        os.rmdir(work)
    except OSError:
        pass

    if not written:
        fail("没有生成任何文件")

    manifest = {
        "input": os.path.abspath(args.input),
        "outputs": written,
        "format": fmt,
        "model": model,
        "seconds": round(time.time() - started, 1),
    }
    if args.manifest:
        with open(args.manifest, "w", encoding="utf-8") as handle:
            json.dump(manifest, handle, ensure_ascii=False, indent=2)
    for key, path in written.items():
        size = os.path.getsize(path) / (1024 * 1024)
        log("%s：%s（%.1f MB）" % (STEM_LABEL.get(key, key), os.path.basename(path), size))
    progress(100, "完成")


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as error:  # noqa: BLE001
        import traceback

        traceback.print_exc()
        fail("分离失败：" + repr(error))
