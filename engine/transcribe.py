#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""格式作坊 · 扒谱引擎

把一首歌拆成人声 / 鼓 / 贝斯 / 吉他 / 钢琴 / 其他（Demucs），
再用 MT3 家族模型把每个声部转成带乐器编号的多轨 MIDI。

调用方（Java 端）只关心两件事：stdout 里的 ``##PROGRESS`` 行，
和 ``--manifest`` 指向的 JSON 清单。

用法示例：
  python transcribe.py --input song.wav --out out_dir --model mr_mt3 \
      --stems 6 --threads 4 --quality standard --manifest out_dir/manifest.json
"""

import argparse
import json
import math
import os
import shutil
import subprocess
import tempfile
import sys
import threading
import time
import traceback

PROGRESS_PREFIX = "##PROGRESS"

# 引擎根目录：模型、torch 缓存都在这里（随安装包分发，不需要联网）
ENGINE_ROOT = os.path.dirname(os.path.abspath(__file__))
os.environ.setdefault("MT3_CHECKPOINT_DIR", os.path.join(ENGINE_ROOT, "models", "mt3"))
os.environ.setdefault("TORCH_HOME", os.path.join(ENGINE_ROOT, "models", "torch"))
os.environ.setdefault("HF_HOME", os.path.join(ENGINE_ROOT, "models", "hf"))
# 彻底离线：这个引擎的权重全部随包分发，任何库想联网下东西都应该直接失败而不是卡住
os.environ["HF_HUB_OFFLINE"] = "1"
os.environ["TRANSFORMERS_OFFLINE"] = "1"
os.environ["HF_DATASETS_OFFLINE"] = "1"
os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
os.environ["HF_HUB_DISABLE_IMPLICIT_TOKEN"] = "1"
os.environ.setdefault("PYTHONIOENCODING", "utf-8")
os.environ.setdefault("NO_PROXY", "*")

# 各声部默认的 GM 音色（1 起，和 MIDI 的 program 差 1）
STEM_PROGRAM = {
    "vocals": 54,   # Synth Voice（人声）
    "drums": 1,     # 打击乐走通道 10，program 其实无所谓
    "bass": 34,     # Electric Bass (finger)
    "guitar": 26,   # Electric Guitar (jazz)
    "piano": 1,     # Acoustic Grand Piano
    "other": 49,    # String Ensemble 1
}

STEM_LABEL = {
    "vocals": "人声",
    "drums": "鼓",
    "bass": "贝斯",
    "guitar": "吉他",
    "piano": "钢琴",
    "other": "其他乐器",
}


def progress(percent, message):
    print(f"{PROGRESS_PREFIX} {int(percent)} {message}", flush=True)


def log(message):
    print(f"##LOG {message}", flush=True)


def human_duration(seconds):
    seconds = int(max(0, seconds))
    if seconds < 60:
        return f"{seconds} 秒"
    if seconds < 3600:
        return f"{seconds // 60} 分 {seconds % 60} 秒"
    return f"{seconds // 3600} 小时 {(seconds % 3600) // 60} 分"


# 模型内部其实是"把整首歌切成 256 帧一段、一次性批量跑 generate"，而且 use_cache=False。
# 这里换成分批 generate（每批几段），好处：
#   1) 每批之间能报真实进度（一首歌 100 多段，进度能一格一格走）
#   2) 顺手试 use_cache=True，不行就自动退回 False
# MR-MT3 自带的 generate 是"每步都把整条已生成序列重新喂进 decoder"（没有 KV 缓存），
# 1024 步 × 越来越长的序列 → 一首歌要跑好几分钟。这里换成带缓存的自定义循环：
#   1) 打开 past_key_values，每步只喂 1 个新 token
#   2) 每几步报一次真实进度（按已解码步数）
_USE_CACHE = False   # KV 缓存试过：能跑但解码语义变了（跑满 1024 步、音符数不同），默认关
EXPECTED_TOKENS_PER_SECOND = 2.5


_CACHED_READY = False
# bf16 在 Zen4（AVX512-BF16）上更快；数值略变，需要回归确认音符数不变
_CACHE_ON = os.environ.get("FW_CACHE", "1") == "1"
# 有 KV 缓存时每步只算 1 个 token，bf16 不提速还会累积漂移 -> 用 fp32；
# 没有缓存时整条重喂，bf16 能快约 30% -> 用 bf16。
_BF16 = os.environ.get("FW_BF16", "0" if _CACHE_ON else "1") != "0"
_COMPILED = {"fn": None}
try:
    import torch as _torch_init
    _torch_init.set_flush_denormal(True)
except Exception:
    pass


def prepare_cached_decoder(adapter):
    """给每层注意力补 layer_idx（Cache 靠它定位层）。

    vendored 的 t5.py 已经改成能接 Cache 对象（past_key_value 参数名、解包偏移、
    get_seq_length 取历史长度），所以这里不再需要 shim。
    """
    global _CACHED_READY
    if _CACHED_READY:
        return True
    decoder = adapter.model.decoder
    for index, block in enumerate(decoder.block):
        try:
            block.layer[0].SelfAttention.layer_idx = index
        except Exception:
            pass
        try:
            block.layer[1].EncDecAttention.layer_idx = index
        except Exception:
            pass
    log("decoder 已就绪：自注意力 / 交叉注意力都走 EncoderDecoderCache")
    _CACHED_READY = True
    return True


def generate_with_progress(adapter, inputs, max_length, base, span, label, started, audio_seconds):
    """接管解码循环：优先 KV 缓存（每步只喂 1 个 token），不行再退回整条重喂。"""
    import torch

    try:
        from transformers.cache_utils import DynamicCache
    except Exception:
        DynamicCache = None

    config = adapter.model.config
    device = adapter.device_str
    batch_size = inputs.shape[0]
    expected_steps = max(40, min(max_length, int(max(1.0, audio_seconds) * EXPECTED_TOKENS_PER_SECOND)))
    want_cache = _CACHE_ON and DynamicCache is not None

    with torch.inference_mode():
        # 只有 decoder 走 bf16：编码器也上 bf16 实测会掉音符（243 → 225，-7%），不划算
        inputs_embeds = adapter.model.proj(inputs)
        encoder_outputs = adapter.model.encoder(inputs_embeds=inputs_embeds, return_dict=True)
        hidden_states = encoder_outputs[0]
        start_token = torch.ones((batch_size, 1), dtype=torch.long, device=device) \
            * config.decoder_start_token_id

        def make_cache():
            from transformers.cache_utils import EncoderDecoderCache
            return EncoderDecoderCache(DynamicCache(), DynamicCache())

        def run(use_cache):
            full = start_token
            unfinished = torch.ones(batch_size, dtype=torch.long, device=device)
            past = make_cache() if use_cache else None
            for step in range(max_length):
                step_input = full[:, -1:] if use_cache else full
                kwargs = {"input_ids": step_input, "encoder_hidden_states": hidden_states,
                          "return_dict": True}
                if use_cache:
                    # 第 0 步也要传（空）缓存，否则位置 0 的 K/V 不会进 cache
                    kwargs["past_key_values"] = past
                    kwargs["use_cache"] = True
                out = adapter.model.decoder(**kwargs)
                if use_cache:
                    # Cache 对象是原地更新的，保持同一个对象；只有返回的也是 Cache 时才替换
                    returned = getattr(out, "past_key_values", None)
                    if returned is not None and hasattr(returned, "update"):
                        past = returned
                logits = adapter.model.lm_head(out[0])
                next_tokens = torch.argmax(logits[:, -1, :].unsqueeze(1), dim=-1)
                next_tokens = next_tokens * unfinished.unsqueeze(-1) \
                    + config.pad_token_id * (1 - unfinished.unsqueeze(-1))
                unfinished[(next_tokens == config.eos_token_id).squeeze(-1)] = 0
                full = torch.cat([full, next_tokens], dim=-1)
                if step % 5 == 0:
                    progress(base + int(span * min(0.97, (step + 1) / expected_steps)),
                             f"{label} 解码 {step + 1} 步（已用 {human_duration(time.time() - started)}）")
                if unfinished.max() == 0:
                    break
            return full, step + 1

        def build_run_inputs():
            if os.environ.get("FW_COMPILE", "0") == "1" and _COMPILED.get("fn") is None:
                try:
                    import torch as _torch
                    started_compile = time.time()
                    _COMPILED["fn"] = _torch.compile(adapter.model.decoder)
                    log(f"decoder 已编译（{human_duration(time.time() - started_compile)}）")
                except Exception as error:
                    log(f"torch.compile 不可用：{error!r}")
            return hidden_states, start_token

        def run_shrink(payload):
            """逐行解码：哪一段先出 EOS 就把它从批里摘掉，后面不再白算。

            与整批一起算到全完成相比，数学上完全等价（同样的输入、同样的 argmax），
            只是省掉已完成行的计算量。一首歌 100 多段，尾部通常只剩几段。
            """
            hidden_all, start = payload
            rows = [start[index:index + 1] for index in range(batch_size)]
            active = list(range(batch_size))
            def pack():
                width = max(int(row.shape[-1]) for row in rows)
                padded = []
                for row in rows:
                    missing = width - int(row.shape[-1])
                    if missing > 0:
                        fill = torch.full((1, missing), int(config.pad_token_id),
                                          dtype=row.dtype, device=row.device)
                        row = torch.cat([row, fill], dim=-1)
                    padded.append(row)
                return torch.cat(padded, dim=0)

            for step in range(max_length):
                if not active:
                    return pack(), step
                index_tensor = torch.tensor(active, dtype=torch.long, device=device)
                inputs_step = torch.cat([rows[index] for index in active], dim=0)
                decoder_fn = _COMPILED.get("fn") or adapter.model.decoder
                with torch.autocast("cpu", dtype=torch.bfloat16, enabled=_BF16):
                    out = decoder_fn(
                        input_ids=inputs_step,
                        encoder_hidden_states=hidden_all.index_select(0, index_tensor),
                        return_dict=True)
                logits = adapter.model.lm_head(out[0])
                next_tokens = torch.argmax(logits[:, -1, :].unsqueeze(1), dim=-1)
                survivors = []
                for offset, index in enumerate(active):
                    token = next_tokens[offset:offset + 1]
                    rows[index] = torch.cat([rows[index], token], dim=-1)
                    if int(token.item()) != int(config.eos_token_id):
                        survivors.append(index)
                active = survivors
                if step % 5 == 0:
                    progress(base + int(span * min(0.97, (step + 1) / expected_steps)),
                             f"{label} 解码 {step + 1} 步，还剩 {len(active)}/{batch_size} 段"
                             f"（已用 {human_duration(time.time() - started)}）")
            return pack(), max_length

        def run_cached_compact(payload):
            """带 KV 缓存 + 完成行压实：某些段先出 EOS 就从批里摘掉（同时裁缓存），
            后面只剩几段时每步只算这几段，不再陪着凑数的段一起空跑。
            """
            hidden_all, start = payload
            encoder_states = hidden_all
            rows = start
            alive = list(range(batch_size))
            finished_rows = [None] * batch_size
            cache = make_cache()
            compacted = False
            step = 0
            for step in range(max_length):
                if not alive:
                    break
                out = adapter.model.decoder(
                    input_ids=rows if step == 0 else rows[:, -1:],
                    encoder_hidden_states=encoder_states,
                    past_key_values=cache,
                    use_cache=True,
                    return_dict=True)
                returned = getattr(out, "past_key_values", None)
                if returned is not None and hasattr(returned, "update"):
                    cache = returned
                logits = adapter.model.lm_head(out[0])[:, -1, :]
                next_tokens = torch.argmax(logits.unsqueeze(1), dim=-1)
                rows = torch.cat([rows, next_tokens], dim=-1)
                done = (next_tokens.squeeze(-1) == int(config.eos_token_id)).tolist()
                if any(done):
                    keep = [index for index, flag in enumerate(done) if not flag]
                    for index, flag in enumerate(done):
                        if flag:
                            finished_rows[alive[index]] = rows[index].unsqueeze(0)
                    if keep:
                        keep_tensor = torch.tensor(keep, dtype=torch.long, device=rows.device)
                        rows = rows.index_select(0, keep_tensor)
                        encoder_states = encoder_states.index_select(0, keep_tensor)
                        for holder in (cache.self_attention_cache, cache.cross_attention_cache):
                            for layer_idx in range(len(holder.key_cache)):
                                if holder.key_cache[layer_idx] is not None:
                                    holder.key_cache[layer_idx] = holder.key_cache[layer_idx]                                         .index_select(0, keep_tensor)
                                if holder.value_cache[layer_idx] is not None:
                                    holder.value_cache[layer_idx] = holder.value_cache[layer_idx]                                         .index_select(0, keep_tensor)
                        alive = [alive[index] for index in keep]
                        compacted = True
                    else:
                        alive = []
                if step % 5 == 0:
                    progress(base + int(span * min(0.97, (step + 1) / expected_steps)),
                             f"{label} 解码 {step + 1} 步，还剩 {len(alive)}/{batch_size} 段"
                             f"（已用 {human_duration(time.time() - started)}）")
            for index, alive_index in enumerate(alive):
                finished_rows[alive_index] = rows[index].unsqueeze(0)
            width = max(int(row.shape[-1]) for row in finished_rows if row is not None)
            packed = []
            for row in finished_rows:
                if row is None:
                    row = start[0:1]
                missing = width - int(row.shape[-1])
                if missing > 0:
                    fill = torch.full((1, missing), int(config.pad_token_id),
                                      dtype=row.dtype, device=row.device)
                    row = torch.cat([row, fill], dim=-1)
                packed.append(row)
            return torch.cat(packed, dim=0), step + 1

        if want_cache:
            try:
                prepare_cached_decoder(adapter)
                result, steps = run_cached_compact(build_run_inputs())
                log(f"{label} KV 缓存解码 {steps} 步（完成段已压实）")
                return result
            except Exception as error:
                import traceback as _tb
                log(f"KV 缓存这条路走不通（{error!r}），退回无缓存")
                for line in _tb.format_exc().splitlines()[-16:]:
                    log("  " + line)
                globals()["_USE_CACHE"] = False
        result, steps = run_shrink(build_run_inputs())
        log(f"{label} 解码 {steps} 步（完成的行提前退出批）")
        return result

# ---------------------------------------------------------------- 长音频分批
# KV 缓存的大小 ∝ 段数 × 序列长度：一首 5 分钟的歌有 140 多段，缓存能吃掉 2~3 GB，
# 机器开始换页之后就会"看着像卡死"。这里按固定段数切块，逐块解码再把音符按时间拼起来。
_SEG_SAMPLES = 128 * 256
_MAX_ROWS_PER_DECODE = int(os.environ.get("FW_MAX_ROWS", "48"))


def transcribe_batched(path, model, threads, device, base, span, label, started):
    """把音频按"最多 N 段"切片，逐片转写后合并成一条 MIDI。"""
    import librosa
    import mido
    import numpy as np
    import pretty_midi

    audio, _ = librosa.load(path, sr=16000, mono=True)
    audio = np.ascontiguousarray(audio, dtype=np.float32)
    total_segments = max(1, int(math.ceil(len(audio) / float(_SEG_SAMPLES))))
    if total_segments <= _MAX_ROWS_PER_DECODE:
        return transcribe_with_heartbeat_single(path, model, threads, device,
                                                base, span, label, started)

    per_chunk = _MAX_ROWS_PER_DECODE * _SEG_SAMPLES
    chunks = []
    position = 0
    while position < len(audio):
        chunks.append((position, min(len(audio), position + per_chunk)))
        position += per_chunk
    log(f"{label} 音频较长（{total_segments} 段），分 {len(chunks)} 块解码，控制内存")

    collected = []
    workdir = tempfile.mkdtemp(prefix="fw-batched-")
    try:
        for index, (begin, end) in enumerate(chunks):
            piece = audio[begin:end]
            part_base = base + int(span * index / float(len(chunks)))
            part_span = max(1, int(span / float(len(chunks))))
            with tempfile.NamedTemporaryFile(suffix=".wav", delete=False, dir=workdir) as handle:
                piece_path = handle.name
            import soundfile as sf
            sf.write(piece_path, piece, 16000, subtype="PCM_16")
            midi = transcribe_with_heartbeat_single(piece_path, model, threads, device,
                                                    part_base, part_span,
                                                    f"{label}·{index + 1}/{len(chunks)}", started)
            midi_path = os.path.join(workdir, f"part{index}.mid")
            midi.save(midi_path)
            parsed = pretty_midi.PrettyMIDI(midi_path)
            offset = begin / 16000.0
            for instrument in parsed.instruments:
                for note in instrument.notes:
                    collected.append((int(note.pitch), offset + float(note.start),
                                      offset + float(note.end), int(note.velocity)))
            os.remove(piece_path)
    finally:
        shutil.rmtree(workdir, ignore_errors=True)

    collected.sort(key=lambda item: item[1])
    merged = os.path.join(tempfile.mkdtemp(prefix="fw-merged-"), "merged.mid")
    write_notes_midi(collected, merged)
    return mido.MidiFile(merged)


def transcribe_with_heartbeat_single(path, model, threads, device, base, span, label, started, expected=None):
    """给 adapter 装一个分批 generate 的 forward，每批之间报真实进度。"""
    import types
    import librosa
    import numpy as np
    import torch

    torch.set_num_threads(max(1, int(threads)))
    install_t5_compat()
    audio, _ = librosa.load(path, sr=16000, mono=True)
    audio = np.ascontiguousarray(audio, dtype=np.float32)

    instance = get_model(model, device)
    audio_seconds = len(audio) / 16000.0

    # YourMT3 这类适配器有自己的 transcribe 管线（不走 model.generate），直接用它
    if not hasattr(getattr(instance, "model", None), "generate"):
        log(f"{label} 用适配器自带的转写流程（{type(instance).__name__}）")
        progress(base, f"{label} 转写中…")
        result = instance.transcribe(audio, sr=16000)
        progress(base + max(1, span), f"{label} 完成")
        return result

    original_forward = instance.forward
    original_generate = instance.model.generate

    def patched_forward(self, features):
        inputs = features['inputs'].to(self.device_str)
        outputs = generate_with_progress(self, inputs, 1024, base, span, label, started,
                                         audio_seconds)
        after_eos = torch.cumsum((outputs == self.model.config.eos_token_id).float(), dim=-1)
        outputs = outputs - 3
        outputs = torch.where(after_eos.bool(), -1, outputs)
        outputs = outputs[:, 1:]
        return {'tokens': outputs.cpu().numpy(), 'frame_times': features['frame_times']}

    instance.forward = types.MethodType(patched_forward, instance)
    try:
        return instance.transcribe(audio, sr=16000)
    finally:
        instance.forward = original_forward
        instance.model.generate = original_generate


def run_ffmpeg(ffmpeg, source, target, sample_rate=44100):
    """统一转成 44.1k / 16bit / 立体声 WAV。"""
    command = [
        ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
        "-i", source,
        "-ac", "2", "-ar", str(sample_rate), "-c:a", "pcm_s16le",
        target,
    ]
    progress(4, "解码音频…")
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    return target


def load_demucs(device):
    from demucs.api import Separator

    return Separator(model="htdemucs_6s", device=device, progress=False)


DEMUCS_CHECKPOINTS = ("5c90dfd2-34c22ccb.th", "955717e8-8726e21a.th")


def ensure_demucs_weights():
    """确认 Demucs 权重在包里；不在就直接报错，绝不去网上拉。"""
    torch_home = os.environ.get("TORCH_HOME", "")
    for folder in (os.path.join(torch_home, "hub", "checkpoints"), torch_home):
        if folder and os.path.isdir(folder):
            for name in DEMUCS_CHECKPOINTS:
                if os.path.isfile(os.path.join(folder, name)):
                    return os.path.join(folder, name)
    raise RuntimeError("找不到 Demucs 权重（应为 models/torch/hub/checkpoints/5c90dfd2-34c22ccb.th），"
                       "完整安装包自带该文件")


def separate(separator, wav, stem_dir, wanted):
    """分离并写出需要的声部，返回 {stem: path}。"""
    import soundfile as sf

    ensure_demucs_weights()
    progress(12, "分离声部（Demucs htdemucs_6s）…")
    origin, stems = separator.separate_audio_file(wav)
    os.makedirs(stem_dir, exist_ok=True)
    result = {}
    total = len(stems)
    for index, (name, audio) in enumerate(stems.items()):
        if name not in wanted:
            continue
        path = os.path.join(stem_dir, f"{name}.wav")
        # torchaudio 2.11 之后 save 要 torchcodec，这里直接用 soundfile 写
        data = audio.detach().cpu().numpy()
        sf.write(path, data.T, separator.samplerate, subtype="PCM_16")
        result[name] = path
        progress(12 + 18 * (index + 1) / max(1, total), f"写出 {STEM_LABEL.get(name, name)}")
    return result


_T5_PATCHED = False


def install_t5_compat():
    """MT3-PyTorch 自带的 T5 代码是老版 HF 的拷贝，调用 T5Block 时用 past_key_values；
    新版 transformers 改名叫 past_key_value，这里做一次参数名兼容。"""
    global _T5_PATCHED
    if _T5_PATCHED:
        return
    import functools
    import inspect

    from transformers.models.t5 import modeling_t5

    original = modeling_t5.T5Block.forward
    parameters = inspect.signature(original).parameters
    if "past_key_values" in parameters or "past_key_value" not in parameters:
        _T5_PATCHED = True
        return

    @functools.wraps(original)
    def forward(self, *args, **kwargs):
        if "past_key_values" in kwargs:
            kwargs.setdefault("past_key_value", kwargs.pop("past_key_values"))
        return original(self, *args, **kwargs)

    modeling_t5.T5Block.forward = forward
    _T5_PATCHED = True
    log("已给 T5Block 打上 past_key_values 兼容补丁")


_MODEL = None
_MODEL_NAME = None


def find_checkpoint(model):
    """在 models/mt3/<model>/ 下找权重文件（.ckpt / .pth），支持子目录。"""
    root = os.path.join(ENGINE_ROOT, "models", "mt3", model)
    if not os.path.isdir(root):
        return None
    candidates = []
    for current, _dirs, files in os.walk(root):
        for name in files:
            if name.endswith((".ckpt", ".pth", ".bin")):
                candidates.append(os.path.join(current, name))
    if not candidates:
        return None
    # 优先 last.ckpt / 体积最大的
    # YourMT3 这类适配器要从文件名里认模型名，所以优先带长名字的权重
    def rank(item):
        name = os.path.basename(item)
        long_name = 0 if len(name) > 20 else 1
        biggest = -os.path.getsize(item)
        return (long_name, biggest)
    candidates.sort(key=rank)
    return candidates[0]


def get_model(model, device):
    """同一个进程里只加载一次权重（每个声部都重新加载会很慢）。"""
    global _MODEL, _MODEL_NAME
    if _MODEL is not None and _MODEL_NAME == model:
        return _MODEL
    if _MODEL is not None and _MODEL_NAME == model + "@quant":
        return _MODEL
    from mt3_infer import load_model

    checkpoint_dir = os.environ.get("MT3_CHECKPOINT_DIR", "")
    log(f"加载模型 {model}（权重目录 {checkpoint_dir}）")
    _load_started = time.time()
    try:
        checkpoint = find_checkpoint(model)
        if checkpoint:
            log(f"{model} 权重：{os.path.basename(checkpoint)}")
        _MODEL = load_model(model, checkpoint_path=checkpoint, device=device,
                            auto_download=False)
    except Exception as error:
        # 选了没打包的模型（例如 mt3_pytorch / yourmt3）：只要 MR-MT3 在就直接回退，
        # 别让整首歌一个声部都扒不出来
        fallback = "mr_mt3"
        if model != fallback and os.path.isdir(os.path.join(ENGINE_ROOT, "models", "mt3", fallback)):
            log(f"{model} 没有随包权重（{error}），自动改用 MR-MT3")
            try:
                _MODEL = load_model(fallback, device=device, auto_download=False)
                _MODEL_NAME = fallback
                log("模型加载完成（回退到 MR-MT3）")
                return _MODEL
            except Exception as fallback_error:
                error = fallback_error
        raise RuntimeError(
            f"加载 {model} 权重失败：{error}。引擎应自带 models/mt3/{model}/ 下的权重，"
            "如果缺失请重装引擎文件（完整安装包已包含）") from error
    # 可选：动态 int8 量化（只压 Linear，精度损失很小，CPU 上常见 2~4 倍）
    mode = os.environ.get("FW_QUANT", "").lower()
    if mode in ("int8", "dynamic"):
        try:
            started_quant = time.time()
            _MODEL.model = torch.quantization.quantize_dynamic(
                _MODEL.model, {torch.nn.Linear}, dtype=torch.qint8)
            log(f"已启用 int8 动态量化（{human_duration(time.time() - started_quant)}）")
            _MODEL_NAME = model + "@quant"
        except Exception as error:
            log(f"量化失败，用原始权重：{error!r}")
            _MODEL_NAME = model
    else:
        _MODEL_NAME = model
    log(f"模型加载完成，用时 {human_duration(time.time() - _load_started)}")
    return _MODEL


CHUNK_SECONDS = 30.0
OVERLAP_SECONDS = 2.0


def duration_of(path):
    try:
        import soundfile as sf
        return float(sf.info(path).duration)
    except Exception:
        return 240.0


def load_audio_16k(path):
    import librosa
    import numpy as np
    audio, _ = librosa.load(path, sr=16000, mono=True)
    return np.ascontiguousarray(audio, dtype=np.float32), 16000


def write_notes_midi(notes, path, program=0, is_drum=False, bpm=120.0):
    """把 (pitch, start, end, velocity) 列表写成 120BPM/480PPQ 的 MIDI。"""
    import mido

    ticks_per_beat = 480
    tempo_bpm = float(bpm) if bpm and bpm > 0 else 120.0
    seconds_per_tick = 60.0 / tempo_bpm / ticks_per_beat
    midi = mido.MidiFile(type=1, ticks_per_beat=ticks_per_beat)
    track = mido.MidiTrack()
    track.append(mido.MetaMessage("track_name", name="track", time=0))
    track.append(mido.MetaMessage("set_tempo", tempo=mido.bpm2tempo(tempo_bpm), time=0))
    channel = 9 if is_drum else 0
    track.append(mido.Message("program_change", channel=channel,
                              program=max(0, min(127, int(program))), time=0))
    events = []
    for pitch, start, end, velocity in notes:
        start_tick = max(0, int(round(start / seconds_per_tick)))
        end_tick = max(start_tick + 1, int(round(max(end, start + 0.05) / seconds_per_tick)))
        events.append((start_tick, 1, int(pitch), int(max(1, min(127, velocity)))))
        events.append((end_tick, 0, int(pitch), 0))
    events.sort(key=lambda item: (item[0], item[1]))
    now = 0
    for tick, kind, pitch, velocity in events:
        track.append(mido.Message("note_on" if kind else "note_off", channel=channel,
                                  note=pitch, velocity=velocity, time=max(0, tick - now)))
        now = max(now, tick)
    midi.tracks.append(track)
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    midi.save(path)
    return path


def transcribe_chunked(audio, sample_rate, model, threads, device, label, base, span, started):
    """按 30 秒窗口转写（MT3 就是按这种窗口训练的）。

    一次性喂整首歌会让 attention 变成平方复杂度，几分钟的歌要十几分钟；
    切窗之后耗时近似线性，而且每片都能报进度。
    """
    import pretty_midi
    import tempfile

    total_seconds = len(audio) / float(sample_rate)
    step = max(5.0, CHUNK_SECONDS - OVERLAP_SECONDS)
    starts = []
    position = 0.0
    while position < total_seconds:
        starts.append(position)
        position += step
    if not starts:
        starts = [0.0]

    collected = []
    for index, chunk_start in enumerate(starts):
        if index == len(starts) - 1:
            chunk_end = total_seconds
        else:
            chunk_end = min(total_seconds, chunk_start + CHUNK_SECONDS)
        begin = int(chunk_start * sample_rate)
        finish = int(chunk_end * sample_rate)
        piece = audio[begin:finish]
        if len(piece) < sample_rate * 0.5:
            continue
        midi = transcribe_midi_array(piece, sample_rate, model, threads, device)
        handle, temp_path = tempfile.mkstemp(suffix=".mid")
        os.close(handle)
        try:
            midi.save(temp_path)
            parsed = pretty_midi.PrettyMIDI(temp_path)
        finally:
            try:
                os.remove(temp_path)
            except OSError:
                pass
        keep_from = 0.0 if index == 0 else OVERLAP_SECONDS / 2.0
        keep_to = (chunk_end - chunk_start) if index == len(starts) - 1 else CHUNK_SECONDS - OVERLAP_SECONDS / 2.0
        for instrument in parsed.instruments:
            for note in instrument.notes:
                if note.start < keep_from or note.start >= keep_to:
                    continue
                collected.append((int(note.pitch), chunk_start + float(note.start),
                                  chunk_start + float(note.end), int(note.velocity)))
        progress(base + int(span * (index + 1) / len(starts)),
                 f"{label} 第 {index + 1}/{len(starts)} 段（已用 {human_duration(time.time() - started)}）")
    collected.sort(key=lambda item: item[1])
    return collected


def transcribe_midi_array(audio, sample_rate, model, threads, device):
    """一段 numpy 音频 → MIDI（复用模型，不重复加载）。"""
    import torch

    torch.set_num_threads(max(1, int(threads)))
    install_t5_compat()
    return get_model(model, device).transcribe(audio, sr=sample_rate)


def transcribe_with_heartbeat(path, model, threads, device, base, span, label, started, expected=None):
    """对外入口：段数少直接解码，段数多就分批（避免 KV 缓存把内存吃光）。"""
    return transcribe_batched(path, model, threads, device, base, span, label, started)


def basic_pitch_available():
    """basic-pitch（Spotify，Apache-2.0）在不在：单乐器转写比 MT3 准，模型只有 0.2 MB。"""
    try:
        import basic_pitch  # noqa: F401
        import onnxruntime  # noqa: F401
        return True
    except Exception:
        return False


def transcribe_basic_pitch(wav, out_midi, label, base, span, started, program=0):
    """用 basic-pitch 转一段单乐器音频，写成分声部 MIDI。"""
    import librosa
    import mido
    import numpy as np
    from basic_pitch.inference import predict

    progress(base, f"{label} basic-pitch 转写…")
    # basic-pitch 内部会按 22050 重采样，这里先统一读一遍，省得它再抱怨
    audio, _ = librosa.load(wav, sr=22050, mono=True)
    audio = np.ascontiguousarray(audio, dtype=np.float32)
    import tempfile
    handle, temp_path = tempfile.mkstemp(suffix=".wav")
    os.close(handle)
    import soundfile as sf
    sf.write(temp_path, audio, 22050, subtype="PCM_16")
    try:
        _model_output, _midi, note_events = predict(
            temp_path,
            onset_threshold=0.35,
            frame_threshold=0.18,
            minimum_note_length=40,
            minimum_frequency=40,
            maximum_frequency=2000,
        )
    finally:
        try:
            os.remove(temp_path)
        except OSError:
            pass
    collected = []
    for start, end, pitch, amplitude, _bend in note_events:
        velocity = int(max(20, min(127, round(float(amplitude) * 127))))
        collected.append((int(pitch), float(start), float(max(end, start + 0.05)), velocity))
    if not collected:
        raise RuntimeError("basic-pitch 没识别出音符")
    write_notes_midi(sorted(collected, key=lambda item: item[1]), out_midi,
                     program=max(0, min(127, int(program))))
    return mido.MidiFile(out_midi)


def transcribe_midi(midi_wav, model, threads, device):
    """调 mt3-infer 把一段音频转成 MIDI（它要的是 numpy 数组，不是路径）。"""
    import librosa
    import numpy as np
    import torch

    torch.set_num_threads(max(1, int(threads)))
    install_t5_compat()
    audio, _ = librosa.load(midi_wav, sr=16000, mono=True)
    audio = np.ascontiguousarray(audio, dtype=np.float32)
    instance = get_model(model, device)
    return instance.transcribe(audio, sr=16000)


def detect_bpm(wav, fallback=120.0):
    """用 librosa 估一下速度；估不出来就用 120。"""
    try:
        import librosa
        import numpy as np

        audio, sr = librosa.load(wav, sr=22050, mono=True)
        if audio.size < sr:
            return fallback
        tempo, _beats = librosa.beat.beat_track(y=audio, sr=sr)
        value = float(np.atleast_1d(tempo)[0])
        while value < 60:
            value *= 2
        while value > 200:
            value /= 2
        return value if value > 0 else fallback
    except Exception:
        return fallback


def quantize_seconds(value, grid):
    """把秒吸附到最近的网格点。"""
    if grid <= 0:
        return value
    return round(value / grid) * grid


def polish_notes(notes):
    """针对三种杂音做定点清理（不动正常音符）：

    1) 抖动：短音夹在两个相同音高中间 -> 并进去
    2) 升降调：连续几个很短的音，音高一路升或一路降 -> 合成一个长音
    3) 偶发大偏移：和前后邻居差 8 个半音以上、又很短的音 -> 折八度或直接删
    """
    if len(notes) < 4:
        return notes

    # 1) 夹在中间的同音抖动
    jitter_fixed = []
    for pitch, start, end in notes:
        short = (end - start) < 0.14
        if short and jitter_fixed and len(jitter_fixed) >= 1:
            previous = jitter_fixed[-1]
            if abs(pitch - previous[0]) <= 2:
                # 和上一个音很接近、又很短：并到上一个音里
                jitter_fixed[-1] = (previous[0], previous[1], max(previous[2], end))
                continue
        jitter_fixed.append((pitch, start, end))
    notes = jitter_fixed

    # 2) 升降调碎音：连续 >=3 个短音且音高单调
    glided = []
    index = 0
    while index < len(notes):
        pitch, start, end = notes[index]
        if (end - start) < 0.16:
            run = [notes[index]]
            cursor = index + 1
            direction = 0
            while cursor < len(notes):
                next_pitch, next_start, next_end = notes[cursor]
                if (next_end - next_start) >= 0.16:
                    break
                step = next_pitch - run[-1][0]
                if step == 0 or abs(step) > 3:
                    break
                sign = 1 if step > 0 else -1
                if direction == 0:
                    direction = sign
                elif sign != direction:
                    break
                run.append(notes[cursor])
                cursor += 1
            if len(run) >= 3:
                # 一串滑音：保留中点音高，时长拼起来
                middle = run[len(run) // 2][0]
                glided.append((middle, run[0][1], run[-1][2]))
                index = cursor
                continue
        glided.append((pitch, start, end))
        index += 1
    notes = glided

    # 3) 偶发大偏移
    stable = []
    for position, (pitch, start, end) in enumerate(notes):
        if 0 < position < len(notes) - 1:
            before = notes[position - 1][0]
            after = notes[position + 1][0]
            median = sorted([before, after])[0] if abs(before - after) > 6 else (before + after) // 2
            if abs(pitch - median) >= 8 and (end - start) < 0.25:
                folded = pitch
                for candidate in (pitch - 12, pitch + 12):
                    if abs(candidate - median) < abs(folded - median):
                        folded = candidate
                if abs(folded - median) <= 4:
                    stable.append((folded, start, end))
                    continue
                # 折不了就丢掉这个孤立的大跳
                continue
        stable.append((pitch, start, end))
    return stable


def _segment_note_track(wav, bpm, fmin_note, fmax_note, program, min_len=0.06, hop=256):
    """通用的单声部跟踪：pYIN 跟基频 -> 切音符，返回 (pitch, start, end, velocity)。"""
    import librosa
    import numpy as np

    audio, sr = librosa.load(wav, sr=22050, mono=True)
    if audio.size == 0:
        return []
    f0, voiced, prob = librosa.pyin(audio, fmin=librosa.note_to_hz(fmin_note),
                                    fmax=librosa.note_to_hz(fmax_note), sr=sr,
                                    frame_length=2048, hop_length=hop, fill_na=np.nan)
    times = librosa.times_like(f0, sr=sr, hop_length=hop)
    pitches = np.full(len(f0), -1, dtype=int)
    for index, value in enumerate(f0):
        if not voiced[index] or not np.isfinite(value) or value <= 0:
            continue
        if prob is not None and prob[index] < 0.2:
            continue
        pitches[index] = int(round(librosa.hz_to_midi(float(value))))

    notes = []
    start_index = None
    current = -1
    stable = 0
    gap = 0
    for index, pitch in enumerate(pitches):
        if pitch < 0:
            gap += 1
            if start_index is not None and gap >= 3:
                if times[index - gap + 1] - times[start_index] >= min_len:
                    notes.append((current, times[start_index], times[index - gap + 1], 96))
                start_index = None
                current = -1
                stable = 0
            continue
        gap = 0
        if start_index is None:
            start_index = index
            current = pitch
            stable = 1
            continue
        if pitch == current:
            stable += 1
            continue
        if stable >= 3:
            if times[index] - times[start_index] >= min_len:
                notes.append((current, times[start_index], times[index], 96))
            start_index = index
            current = pitch
            stable = 1
        else:
            current = pitch
            stable = 1
    if start_index is not None:
        notes.append((current, times[start_index], times[-1], 96))
    return notes


def _chord_track(wav, bpm):
    """用色度特征 + 三和弦模板猜和弦，每个和弦写成三音块。"""
    import librosa
    import numpy as np

    audio, sr = librosa.load(wav, sr=22050, mono=True)
    if audio.size == 0:
        return []
    tempo = float(bpm or 120.0)
    beat = 60.0 / tempo
    chroma = librosa.feature.chroma_cqt(y=audio, sr=sr, hop_length=512)
    times = librosa.times_like(chroma, sr=sr, hop_length=512)

    # 大/小三和弦模板
    templates = []
    for root in range(12):
        major = np.zeros(12)
        minor = np.zeros(12)
        for offset, weight in ((0, 1.0), (4, 0.9), (7, 0.85)):
            major[(root + offset) % 12] = weight
        for offset, weight in ((0, 1.0), (3, 0.9), (7, 0.85)):
            minor[(root + offset) % 12] = weight
        templates.append(("maj", root, major))
        templates.append(("min", root, minor))

    chords = []
    duration = float(times[-1]) if len(times) else 0.0
    step = beat * 2  # 每两拍判一次，和声变化一般不会更快
    position = 0.0
    previous = None
    while position + 0.1 < duration:
        low = int(np.searchsorted(times, position))
        high = int(np.searchsorted(times, position + step))
        if high <= low:
            break
        segment = chroma[:, low:high].mean(axis=1)
        if segment.max() <= 0:
            position += step
            continue
        segment = segment / segment.max()
        best = None
        for kind, root, template in templates:
            score = float(np.dot(segment, template) / (np.linalg.norm(template) + 1e-9))
            if best is None or score > best[0]:
                best = (score, kind, root)
        if best and best[0] > 0.55:
            key = (best[1], best[2])
            if key != previous:
                chords.append((best[1], best[2], position, min(position + step, duration)))
                previous = key
        position += step
    return chords


def _drum_track(wav, bpm):
    """起音检测 + 频段判别，粗分底鼓 / 军鼓 / 踩镲。"""
    import librosa
    import numpy as np

    audio, sr = librosa.load(wav, sr=22050, mono=True)
    if audio.size == 0:
        return []
    onset_frames = librosa.onset.onset_detect(y=audio, sr=sr, hop_length=512,
                                              backtrack=True)
    times = librosa.frames_to_time(onset_frames, sr=sr, hop_length=512)
    spectrogram = np.abs(librosa.stft(audio, n_fft=1024, hop_length=512))
    frequencies = librosa.fft_frequencies(sr=sr, n_fft=1024)
    low_band = frequencies < 150
    mid_band = (frequencies >= 150) & (frequencies < 2500)
    high_band = frequencies >= 2500

    events = []
    for frame, moment in zip(onset_frames, times):
        column = spectrogram[:, frame]
        low = float(column[low_band].sum())
        mid = float(column[mid_band].sum())
        high = float(column[high_band].sum())
        if low >= mid and low >= high:
            pitch = 36  # 底鼓
        elif mid >= high:
            pitch = 38  # 军鼓
        else:
            pitch = 42  # 踩镲
        events.append((pitch, float(moment)))
    return events


def clean_poly_track(notes, min_len=0.12, merge_gap=0.08, max_poly=4,
                     low=28, high=100):
    """给复音乐器（吉他/钢琴）降噪：去泛音、限声部数。

    basic-pitch 在分离出来的吉他/钢琴轨上会把泛音、残响全抓进来，
    一条轨能出八九千个音，听感就是"嗡嗡一片"。这里做四件事：
      1) 丢掉短于 min_len 的音（泛音通常是瞬间的）
      2) 同音高、间隔小于 merge_gap 的合并
      3) 每个 30ms 窗口最多留 max_poly 个音（超出留力度最大的）
      4) 超出 low~high 音域的音直接丢
    """
    if not notes:
        return []

    # 1) 音域过滤 + 时长过滤
    kept = []
    for pitch, start, end, velocity in notes:
        if pitch < low or pitch > high:
            continue
        if end - start < min_len:
            continue
        kept.append((pitch, float(start), float(end), int(velocity)))
    if not kept:
        return []

    # 2) 同音高合并
    kept.sort(key=lambda item: (item[0], item[1]))
    merged = []
    for pitch, start, end, velocity in kept:
        if merged and merged[-1][0] == pitch and start - merged[-1][2] < merge_gap:
            previous = merged[-1]
            merged[-1] = (previous[0], previous[1], max(previous[2], end),
                          max(previous[3], velocity))
        else:
            merged.append((pitch, start, end, velocity))

    # 3) 限声部：按 30ms 窗口，超过 max_poly 就留力度大的
    merged.sort(key=lambda item: item[1])
    window = 0.03
    result = []
    index = 0
    while index < len(merged):
        window_end = merged[index][1] + window
        group = []
        while index < len(merged) and merged[index][1] < window_end:
            group.append(merged[index])
            index += 1
        if len(group) > max_poly:
            group.sort(key=lambda item: item[3], reverse=True)
            group = group[:max_poly]
        result.extend(group)
    # 4) 八度重复：同音级、相差 12 半音、间隔很近的，只留低八度那个
    #    （basic-pitch 常把基频和泛音同时报出来，听起来像两条重叠的旋律）
    result.sort(key=lambda item: item[1])
    deduped = []
    for pitch, start, end, velocity in result:
        duplicate = False
        for index in range(len(deduped) - 1, max(-1, len(deduped) - 8), -1):
            other_pitch, other_start, _other_end, _other_velocity = deduped[index]
            if abs(start - other_start) > 0.06:
                break
            if pitch % 12 == other_pitch % 12 and abs(pitch - other_pitch) == 12:
                duplicate = True
                break
        if not duplicate:
            deduped.append((pitch, start, end, velocity))
    return deduped


def write_arrangement(path, melody_notes, bass_notes, chords, drums, bpm,
                      guitar=None, piano=None):
    """四条轨写成一个 type-1 MIDI（旋律 / 贝斯 / 和弦 / 鼓）。"""
    import mido

    ticks_per_beat = 480
    tempo_bpm = float(bpm) if bpm and bpm > 0 else 120.0
    seconds_per_tick = 60.0 / tempo_bpm / ticks_per_beat
    midi = mido.MidiFile(type=1, ticks_per_beat=ticks_per_beat)
    midi.tracks.append(mido.MidiTrack())
    midi.tracks[0].append(mido.MetaMessage("set_tempo", tempo=mido.bpm2tempo(tempo_bpm), time=0))
    midi.tracks[0].append(mido.MetaMessage("track_name", name="Tempo", time=0))

    def rounded(seconds):
        return max(0, int(round(seconds / seconds_per_tick)))

    def new_track(name, program, channel, is_drum=False):
        track = mido.MidiTrack()
        track.append(mido.MetaMessage("track_name", name=name, time=0))
        track.append(mido.Message("program_change", channel=channel,
                                  program=program if not is_drum else 0, time=0))
        return track

    def fill(track, notes, channel):
        events = []
        for pitch, start, end, velocity in notes:
            begin = rounded(start)
            finish = max(begin + 1, rounded(max(end, start + 0.03)))
            events.append((begin, 1, int(pitch), int(max(1, min(127, velocity)))))
            events.append((finish, 0, int(pitch), 0))
        events.sort(key=lambda item: (item[0], item[1]))
        now = 0
        for tick, kind, pitch, velocity in events:
            track.append(mido.Message("note_on" if kind else "note_off", channel=channel,
                                      note=pitch, velocity=velocity, time=max(0, tick - now)))
            now = max(now, tick)

    # 旋律
    melody_track = new_track("Melody", 73, 0)
    fill(melody_track, melody_notes, 0)
    midi.tracks.append(melody_track)

    # 贝斯
    bass_track = new_track("Bass", 33, 1)
    fill(bass_track, bass_notes, 1)
    midi.tracks.append(bass_track)

    # 和弦：每个和弦写成三音块（放在中音区）
    chord_notes = []
    for kind, root, start, end in chords:
        offsets = (0, 4, 7) if kind == "maj" else (0, 3, 7)
        for offset in offsets:
            chord_notes.append((48 + root + offset, start, end, 72))
    chord_track = new_track("Chords", 0, 2)
    fill(chord_track, chord_notes, 2)
    midi.tracks.append(chord_track)

    # 吉他 / 钢琴（可选）
    if guitar:
        guitar_track = new_track("Guitar", 25, 3)
        fill(guitar_track, guitar, 3)
        midi.tracks.append(guitar_track)
    if piano:
        piano_track = new_track("Piano", 0, 4)
        fill(piano_track, piano, 4)
        midi.tracks.append(piano_track)

    # 鼓
    drum_notes = [(pitch, moment, moment + 0.09, 100) for pitch, moment in drums]
    drum_track = new_track("Drums", 0, 9, is_drum=True)
    fill(drum_track, drum_notes, 9)
    midi.tracks.append(drum_track)

    midi.save(path)
    return len(melody_notes), len(bass_notes), len(chord_notes), len(drum_notes)


def melody_from_audio(wav, out_midi, bpm=None, subdivision=4, program=73, clean_level=1):
    """用 pYIN 跟基频再切成音符，专门给"单声部主旋律"用。

    为什么不用音符级模型：Basic Pitch / MT3 这类是"帧 -> 音符"的判别模型，
    对弱起、连奏、滑音容易整段漏掉；pYIN 逐帧给基频（每 10ms 一个），
    只要人声在唱就一定有声，再按"音高稳定"切分成音符，覆盖率天然更高。
    （参考：2026 CBEB 论文实测单声部旋律 pYIN 管线的符号错误率 8.6%，Basic Pitch 36.4%）
    """
    import librosa
    import numpy as np

    hop = 256
    frame_length = 2048
    # 去噪档位：(置信度门限, 能量门限, 补缝上限倍数)
    level = int(clean_level) if str(clean_level).isdigit() else 1
    conf_gate, energy_gate, fill_mult = {
        0: (0.0, 0.0, 2),
        1: (0.15, 0.08, 1),
        2: (0.35, 0.25, 1),
    }.get(level, (0.15, 0.08, 1))
    audio, sr = librosa.load(wav, sr=22050, mono=True)
    if audio.size == 0:
        raise RuntimeError("音频是空的")

    # fmin 提到 G2：再低的多半是贝斯漏进来的低频，不是人声
    f0, voiced_flag, voiced_prob = librosa.pyin(
        audio,
        fmin=librosa.note_to_hz("G2"),
        fmax=librosa.note_to_hz("C7"),
        sr=sr,
        frame_length=frame_length,
        hop_length=hop,
        fill_na=np.nan,
    )
    times = librosa.times_like(f0, sr=sr, hop_length=hop)
    frame_seconds = hop / float(sr)

    # 1) 逐帧转成 MIDI 音高（没声的帧记 -1）
    pitches = np.full(len(f0), -1, dtype=int)
    for index, value in enumerate(f0):
        if not voiced_flag[index] or not np.isfinite(value) or value <= 0:
            continue
        # 置信度太低（气声、齿音、伴奏漏音）就别当人声
        if voiced_prob is not None and voiced_prob[index] < conf_gate:
            continue
        pitches[index] = int(round(librosa.hz_to_midi(float(value))))

    # 2) 切分：音高稳定 3 帧以上才算一个音；静音超过 3 帧就断开
    notes = []
    start_index = None
    current_pitch = -1
    stable_count = 0
    gap_count = 0
    for index, pitch in enumerate(pitches):
        if pitch < 0:
            gap_count += 1
            if start_index is not None and gap_count >= 3:
                end_time = times[index - gap_count + 1]
                notes.append((current_pitch, times[start_index], end_time))
                start_index = None
                current_pitch = -1
                stable_count = 0
            continue
        gap_count = 0
        if start_index is None:
            start_index = index
            current_pitch = pitch
            stable_count = 1
            continue
        if pitch == current_pitch:
            stable_count += 1
            continue
        # 音高变了：稳定了 3 帧以上才承认新音，否则当抖动忽略
        if stable_count >= 3:
            notes.append((current_pitch, times[start_index], times[index]))
            start_index = index
            current_pitch = pitch
            stable_count = 1
        else:
            current_pitch = pitch
            stable_count = 1
    if start_index is not None:
        notes.append((current_pitch, times[start_index], times[-1]))

    # 3) 洗数据：太短的丢掉、同音很近的合并
    cleaned = []
    for pitch, start, end in notes:
        if end - start < 0.05:
            continue
        if cleaned and cleaned[-1][0] == pitch and start - cleaned[-1][2] < 0.08:
            previous = cleaned[-1]
            cleaned[-1] = (previous[0], previous[1], max(previous[2], end))
        else:
            cleaned.append((pitch, start, end))
    if not cleaned:
        raise RuntimeError("pYIN 没跟到有效的人声")

    # 能量门：弱到只有中位数一小部分的音，基本是伴奏漏音
    energies = []
    for pitch, start, end in cleaned:
        low = int(max(0, start * sr))
        high = int(min(len(audio), end * sr))
        if high > low:
            energies.append(float(np.sqrt(np.mean(audio[low:high] ** 2))))
        else:
            energies.append(0.0)
    if energies:
        median_energy = float(np.median(energies)) or 1e-6
        kept = []
        for (pitch, start, end), energy in zip(cleaned, energies):
            if energy >= median_energy * energy_gate:
                kept.append((pitch, start, end))
        if len(kept) >= 8:
            cleaned = kept

    # 孤立的单点噪点：很短、且和前后音都差 5 个半音以上
    filtered = []
    for index, (pitch, start, end) in enumerate(cleaned):
        short = (end - start) < 0.07
        if short and 0 < index < len(cleaned) - 1:
            before = abs(pitch - cleaned[index - 1][0])
            after_pitch = abs(pitch - cleaned[index + 1][0])
            if before >= 5 and after_pitch >= 5:
                continue
        filtered.append((pitch, start, end))
    if len(filtered) >= 8:
        cleaned = filtered

    # 3.5) 定点清理：抖动 / 升降调碎音 / 偶发大偏移
    cleaned = polish_notes(cleaned)
    if not cleaned:
        raise RuntimeError("清理后没有音符了")

    # 4) 补缝 + 对齐网格
    grid = 60.0 / float(bpm or 120.0) / float(max(1, subdivision))

    def snap(value):
        return round(value / grid) * grid

    filled = []
    for index, (pitch, start, end) in enumerate(cleaned):
        if index + 1 < len(cleaned):
            next_start = cleaned[index + 1][1]
            if 0 < next_start - end <= grid * fill_mult:
                end = next_start
        filled.append((pitch, snap(start), max(snap(end), snap(start) + grid)))

    collected = []
    for pitch, start, end in filled:
        collected.append((int(pitch), float(start), float(end), 96))
    write_notes_midi(collected, out_midi, program=max(0, min(127, int(program))),
                     bpm=bpm or 120.0)
    return out_midi, len(cleaned)


def write_part_midi(midi, path, bpm=None, subdivision=4, program=None):
    """统一重写成 120 BPM / 480 PPQ 的 MIDI：把秒换算成 tick，
    这样 Java 端读出来的时长、小节才对得上（引擎原生 MIDI 的 PPQ 是它自己的）。

    bpm 给了就把音符吸附到那个速度的 subdivision 分音符网格（4 = 十六分音符）：
    谱面立刻从"歪歪扭扭"变成能对齐小节的样子。"""
    import mido
    import pretty_midi

    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    midi.save(path)
    pretty = pretty_midi.PrettyMIDI(path)
    ticks_per_beat = 480
    tempo_bpm = float(bpm) if bpm and bpm > 0 else 120.0
    seconds_per_tick = 60.0 / tempo_bpm / ticks_per_beat

    def to_tick(seconds):
        return max(0, int(round(seconds / seconds_per_tick)))

    grid = 0.0
    if bpm and bpm > 0 and subdivision > 0:
        grid = 60.0 / float(bpm) / float(subdivision)

    def snap(value):
        if grid <= 0:
            return value
        return round(value / grid) * grid

    out = mido.MidiFile(type=1, ticks_per_beat=ticks_per_beat)
    for index, instrument in enumerate(pretty.instruments):
        track = mido.MidiTrack()
        track.append(mido.MetaMessage("track_name", name=f"track {index + 1}", time=0))
        track.append(mido.MetaMessage("set_tempo", tempo=mido.bpm2tempo(tempo_bpm), time=0))
        channel = 9 if instrument.is_drum else (index % 15)
        # program 给了就按声部强制音色（basic-pitch 出来的都是钢琴，必须覆盖）
        chosen = instrument.program if program is None else program
        if instrument.is_drum:
            chosen = 0
        track.append(mido.Message("program_change", channel=channel,
                                  program=max(0, min(127, chosen)), time=0))
        events = []
        for note in instrument.notes:
            start = snap(note.start)
            end = max(snap(note.end), start + (grid if grid > 0 else 0.02))
            events.append((to_tick(start), 1, note.pitch, max(1, min(127, note.velocity))))
            events.append((to_tick(end), 0, note.pitch, 0))
        events.sort(key=lambda item: (item[0], item[1]))
        now = 0
        for tick, kind, pitch, velocity in events:
            track.append(mido.Message("note_on" if kind else "note_off", channel=channel,
                                      note=int(pitch), velocity=int(velocity),
                                      time=max(0, tick - now)))
            now = max(now, tick)
        out.tracks.append(track)
    out.save(path)
    return path


def describe_midi_file(path):
    """mt3-infer 返回的是 mido.MidiFile，这里用 pretty_midi 读回来摊平成清单。"""
    import pretty_midi

    return describe_midi(pretty_midi.PrettyMIDI(path))


def describe_midi(midi):
    """把 PrettyMIDI 里的乐器摊平，给 Java 端做清单。"""
    parts = []
    for index, instrument in enumerate(getattr(midi, "instruments", [])):
        if not instrument.notes:
            continue
        pitches = [int(note.pitch) for note in instrument.notes]
        parts.append({
            "index": index,
            "program": int(getattr(instrument, "program", 0)) + 1,
            "isDrum": bool(getattr(instrument, "is_drum", False)),
            "name": str(getattr(instrument, "name", "") or ""),
            "noteCount": len(instrument.notes),
            "lowPitch": min(pitches),
            "highPitch": max(pitches),
        })
    return parts


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--model", default="mr_mt3")
    parser.add_argument("--stems", default="6")
    parser.add_argument("--threads", type=int, default=0)
    parser.add_argument("--quality", default="standard")
    parser.add_argument("--vocal", default="on")
    parser.add_argument("--instrumental-audio", action="store_true",
                        help="顺便写一份 instrumental.wav（除人声外的乐器混音），做纯音乐用")
    parser.add_argument("--melody-simple", action="store_true",
                        help="只要一条单轨旋律（默认给完整编曲骨架）")
    parser.add_argument("--arrangement", action="store_true",
                        help="额外生成多轨编曲骨架（旋律+贝斯+和弦+鼓）")
    parser.add_argument("--melody-clean", default="1",
                        help="去噪档位：0 保留最多 / 1 平衡 / 2 更干净")
    parser.add_argument("--melody-only", action="store_true",
                        help="认歌模式：只分离人声，用 pYIN 跟出一条主旋律，只出一个 MIDI")
    parser.add_argument("--melody", action="store_true",
                        help="额外用 pYIN 跟基频抽一条主旋律（单声部）")
    parser.add_argument("--no-basic-pitch", action="store_true",
                        help="声部转写不用 basic-pitch，全部走 MT3")
    parser.add_argument("--mode", default="stems", help="stems=逐声部扒谱，mix=整段一次扒")
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--device", default="auto")
    parser.add_argument("--manifest", default="")
    args = parser.parse_args()

    os.makedirs(args.out, exist_ok=True)
    started = time.time()
    use_basic_pitch = (not args.no_basic_pitch) and basic_pitch_available()
    if use_basic_pitch:
        log("声部转写用 basic-pitch（单乐器更准），整段仍用 MT3")
    threads = args.threads if args.threads > 0 else max(1, (os.cpu_count() or 4) // 2)
    device = "cpu"
    if args.device in ("auto", "cuda"):
        try:
            import torch
            if torch.cuda.is_available():
                device = "cuda"
        except Exception:
            device = "cpu"
    log(f"设备 {device}，线程 {threads}，模型 {args.model}，模式 {args.mode}")
    if args.stems in ("2", "4", "6"):
        hints = {"2": "几分钟", "4": "十分钟上下", "6": "十五分钟上下"}
        log(f"提示：{args.stems} 声部在 CPU 上大约要 {hints[args.stems]}，期间进度条会慢慢走，可以随时取消")

    manifest = {
        "input": os.path.abspath(args.input),
        "model": args.model,
        "quality": args.quality,
        "device": device,
        "threads": threads,
        "mode": args.mode,
        "stems": {},
        "tracks": [],
        "seconds": 0.0,
    }

    wav = os.path.join(args.out, "_source.wav")
    try:
        run_ffmpeg(args.ffmpeg, args.input, wav)
    except subprocess.CalledProcessError as error:
        message = (error.stderr or b"").decode("utf-8", "replace")[-500:]
        log("FFmpeg 解码失败：" + message)
        hint = "解码失败，无法扒谱"
        if "Invalid data" in message or "does not contain any stream" in message:
            hint = "这不是音频文件（或编码不认识），换一个音频再试"
        elif "No such file" in message:
            hint = "找不到这个文件，可能被移动或删除了"
        print("##ERROR " + hint, flush=True)
        return 2

    detected_bpm = None
    try:
        detected_bpm = detect_bpm(wav)
        log("检测到速度 %.1f BPM，音符会对齐到十六分音符网格" % detected_bpm)
    except Exception as bpm_error:
        log("速度检测失败（%r），不做量化" % (bpm_error,))

    import torch
    torch.set_num_threads(max(1, threads))

    # 量一下时长，按"每段音频要多少倍实时"估算；第一个声部跑完用实测值校正
    audio_seconds = 0.0
    try:
        import soundfile as sf
        audio_seconds = float(sf.info(wav).duration)
    except Exception as error:
        log(f"读时长失败（不影响扒谱）：{error!r}")
    # 实测（Ryzen 9600X / 12 线程 / MR-MT3）：60 秒音频约 137 秒，其中约 45 秒是加载权重，其余约 1.2 倍时长
    factor = 1.2
    measured = None
    if audio_seconds > 0:
        log(f"音频时长 {human_duration(audio_seconds)}，"
            f"单声部预计约 {human_duration(45 + audio_seconds * factor)}")

    # 1) 分离声部（可选）
    wanted = []
    if args.stems in ("2", "4", "6"):
        wanted = {
            "2": ["vocals", "other"],
            "4": ["vocals", "drums", "bass", "other"],
            "6": ["vocals", "drums", "bass", "guitar", "piano", "other"],
        }[args.stems]
    stem_paths = {}
    if wanted:
        try:
            separator = load_demucs(device)
            stem_paths = separate(separator, wav, os.path.join(args.out, "stems"), wanted)
            manifest["stems"] = stem_paths
            # 纯音乐用：把除人声外的声部加起来存一份 instrumental.wav（复用这次分离，不重复跑）
            if args.instrumental_audio:
                try:
                    import soundfile as sf

                    import numpy as np

                    backing = None
                    rate = 44100
                    for stem_name, stem_file in stem_paths.items():
                        if stem_name == "vocals":
                            continue
                        data, rate = sf.read(stem_file, always_2d=True)
                        backing = data if backing is None else backing + data
                    if backing is not None:
                        instrumental_path = os.path.join(args.out, "instrumental.wav")
                        peak = float(np.max(np.abs(backing))) or 1.0
                        if peak > 1.0:
                            backing = backing / peak
                        sf.write(instrumental_path, backing, rate, subtype="PCM_24")
                        manifest["instrumental_audio"] = instrumental_path
                        log("伴奏音频：instrumental.wav")
                except Exception as audio_error:
                    log("伴奏音频失败：" + repr(audio_error))
            progress(32, "声部分离完成")
        except Exception as error:
            log("声部分离失败，退回整段扒谱：" + repr(error))
            traceback.print_exc()
            stem_paths = {}
            wanted = []

    if args.melody_only:
        # 认歌模式：先试人声，人声几乎没有（纯音乐）就退回其他声部、再退回整段
        candidates = []
        vocals_path = stem_paths.get("vocals") if stem_paths else None
        other_path = stem_paths.get("other") if stem_paths else None
        if vocals_path and os.path.isfile(vocals_path):
            candidates.append(("人声", vocals_path))
        if other_path and os.path.isfile(other_path):
            candidates.append(("其他乐器", other_path))
        candidates.append(("整段音频", wav))

        melody_path = os.path.join(args.out, "midi", "melody.mid")
        os.makedirs(os.path.dirname(melody_path), exist_ok=True)
        best = None
        for label, candidate in candidates:
            try:
                progress(40, f"跟基频（{label}）…")
                trial_path = melody_path if best is None else melody_path + ".trial"
                _, count = melody_from_audio(candidate, trial_path,
                                             bpm=detected_bpm, program=73,
                                             clean_level=args.melody_clean)
                log(f"{label}：pYIN 切出 {count} 个音")
                if best is None or count > best[2] * 1.3:
                    best = (label, trial_path, count)
                if count >= 12:
                    break
            except Exception as error:
                log(f"{label} 没跟出旋律：{error!r}")
                continue

        if best is None or best[2] < 4:
            print("##ERROR 这首歌里没找到能当主旋律的线条（纯音乐建议手动指定声部）", flush=True)
            raise SystemExit(1)

        label, best_path, count = best
        if best_path != melody_path:
            import shutil

            shutil.move(best_path, melody_path)
        for leftover in (melody_path + ".trial",):
            try:
                os.remove(leftover)
            except OSError:
                pass
        # 默认给完整编曲骨架；只有显式 --melody-simple 才退回单轨旋律
        if args.melody_simple:
            manifest["tracks"].append({
                "source": "melody",
                "label": "主旋律",
                "program": 73,
                "midi": melody_path,
                "parts": describe_midi_file(melody_path),
            })
            log(f"主旋律：来自{label}，{count} 个音（单轨）")
            manifest["seconds"] = round(time.time() - started, 1)
            manifest_path = args.manifest or os.path.join(args.out, "manifest.json")
            with open(manifest_path, "w", encoding="utf-8") as handle:
                json.dump(manifest, handle, ensure_ascii=False, indent=2)
            progress(100, "完成")
            return 0

        try:
            progress(75, "补贝斯、和弦、鼓…")
            bass_notes = []
            bass_path = stem_paths.get("bass") if stem_paths else None
            if bass_path and os.path.isfile(bass_path):
                bass_notes = _segment_note_track(bass_path, detected_bpm, "C1", "C4", 33)
            drums_source = stem_paths.get("drums") if stem_paths else None
            drums = _drum_track(drums_source if (drums_source and os.path.isfile(drums_source)) else wav,
                                detected_bpm)
            chords = _chord_track(wav, detected_bpm)

            # 六声部分离时，吉他和钢琴各补一条轨（用 basic-pitch 抓复音）
            guitar_notes = []
            piano_notes = []
            for stem_name, target_list in (("guitar", guitar_notes), ("piano", piano_notes)):
                stem_file = stem_paths.get(stem_name) if stem_paths else None
                if not stem_file or not os.path.isfile(stem_file):
                    continue
                try:
                    temp_midi = os.path.join(args.out, "midi", f"{stem_name}_bp.mid")
                    transcribe_basic_pitch(stem_file, temp_midi, stem_name, 55, 4, started,
                                           program=25 if stem_name == "guitar" else 0)
                    import pretty_midi

                    parsed_stem = pretty_midi.PrettyMIDI(temp_midi)
                    for instrument in parsed_stem.instruments:
                        for note in instrument.notes:
                            target_list.append((note.pitch, float(note.start),
                                                float(note.end), int(note.velocity)))
                    raw_count = len(target_list)
                    if stem_name == "guitar":
                        target_list[:] = clean_poly_track(target_list, 0.12, 0.08, 4, 40, 90)
                    else:
                        target_list[:] = clean_poly_track(target_list, 0.12, 0.08, 4, 24, 100)
                    log(f"{stem_name}：basic-pitch {raw_count} 个音 → 清洗后 {len(target_list)} 个音")
                except Exception as stem_error:
                    log(f"{stem_name} 转写失败：{stem_error!r}")
            arrangement_path = os.path.join(args.out, "midi", "arrangement.mid")
            melody_notes = []
            for part in describe_midi_file(melody_path):
                pass
            # 重新读回旋律音符，用于合并写盘
            import pretty_midi

            parsed = pretty_midi.PrettyMIDI(melody_path)
            for instrument in parsed.instruments:
                for note in instrument.notes:
                    melody_notes.append((note.pitch, float(note.start), float(note.end),
                                         int(note.velocity)))
            counts = write_arrangement(arrangement_path, melody_notes, bass_notes,
                                       chords, drums, detected_bpm,
                                       guitar=guitar_notes, piano=piano_notes)
            manifest["tracks"].append({
                "source": "melody",
                "label": "编曲骨架（旋律+贝斯+和弦+鼓）",
                "program": 73,
                "midi": arrangement_path,
                "parts": describe_midi_file(arrangement_path),
            })
            log("编曲骨架：旋律 %d / 贝斯 %d / 和弦 %d / 鼓 %d 个音"
                % counts)
        except Exception as arrange_error:
            log("补编曲失败，只给旋律：" + repr(arrange_error))
            manifest["tracks"].append({
                "source": "melody",
                "label": "主旋律",
                "program": 73,
                "midi": melody_path,
                "parts": describe_midi_file(melody_path),
            })
            log(f"主旋律：来自{label}，{count} 个音")
        if args.instrumental_audio and manifest.get("instrumental_audio"):
            log("伴奏音频：instrumental.wav")
        manifest["seconds"] = round(time.time() - started, 1)
        manifest_path = args.manifest or os.path.join(args.out, "manifest.json")
        with open(manifest_path, "w", encoding="utf-8") as handle:
            json.dump(manifest, handle, ensure_ascii=False, indent=2)
        progress(100, "完成")
        return 0

    mix_output = args.vocal != "on"
    sources = []
    if args.mode == "mix" or not stem_paths:
        sources = [("mix", wav)]
    else:
        sources = [(name, path) for name, path in stem_paths.items()]

    # 2) 逐段扒谱
    tracks = []
    total = max(1, len(sources))
    for index, (name, path) in enumerate(sources):
        base = 35 + int(55 * index / total)
        if measured is not None:
            per_stem = measured
        elif audio_seconds > 0:
            per_stem = 45.0 + audio_seconds * factor
        else:
            per_stem = 600.0
        progress(base, f"扒谱：{STEM_LABEL.get(name, name)}（{index + 1}/{len(sources)}）")
        stem_started = time.time()
        try:
            # 单乐器优先 basic-pitch：它本来就是"一次只认一个乐器"的模型，比 MT3 准，
            # 而且 12 秒的音频只要 1 秒；失败或没装就退回 MT3。
            midi = None
            # 鼓是打击乐，basic-pitch 是音高模型，对鼓没用，交给 MT3
            stem_program = max(0, min(127, STEM_PROGRAM.get(name, 1) - 1))
            if use_basic_pitch and name != "drums":
                try:
                    temp_out = os.path.join(args.out, "midi", f"{name}.basicpitch.mid")
                    os.makedirs(os.path.dirname(temp_out), exist_ok=True)
                    midi = transcribe_basic_pitch(
                        path, temp_out, STEM_LABEL.get(name, name), base, 8, started,
                        program=stem_program)
                except Exception as bp_error:
                    log(f"{name} basic-pitch 失败，退回 MT3：{repr(bp_error)}")
                    midi = None
            if midi is None:
                midi = transcribe_with_heartbeat(path, args.model, threads, device,
                                                 base, int(55 * 1.0 / total) + 8,
                                                 STEM_LABEL.get(name, name), started, per_stem)
            # 用这一段的实测倍率校正后面的估算
            used = time.time() - stem_started
            if used > 5:
                measured = used
                log(f"{STEM_LABEL.get(name, name)} 解码用时 {used:.1f} 秒")
        except Exception as error:
            log(f"{name} 扒谱失败：{repr(error)}")
            traceback.print_exc()
            continue
        midi_path = write_part_midi(midi, os.path.join(args.out, "midi", f"{name}.mid"),
                                    bpm=detected_bpm, program=stem_program)
        parts = describe_midi_file(midi_path)
        manifest["tracks"].append({
            "source": name,
            "label": STEM_LABEL.get(name, name),
            "program": STEM_PROGRAM.get(name, 1),
            "midi": midi_path,
            "parts": parts,
        })
        log(f"{name}：{sum(part['noteCount'] for part in parts)} 个音，{len(parts)} 条乐器轨")
        progress(base + int(40 / total), f"完成 {STEM_LABEL.get(name, name)}")
        if midi_output_needed(name, args.vocal) and name == "vocals":
            pass

    # 3) 整段 MIDI：只在"没有分出声部"或用户明确要 mix 时才跑。
    #    以前每首歌跑完声部都要再整段跑一遍，而且走的是老的 transcribe_midi（不分块、
    #    没有心跳），145 段一次性塞进 KV 缓存 -> 内存打满、看着像卡死。
    need_mix = args.mode == "mix" or not any(t["source"] != "mix" for t in manifest["tracks"])
    if need_mix and (mix_output or not stem_paths):
        try:
            progress(92, "整段扒谱…")
            midi = transcribe_with_heartbeat(wav, args.model, threads, device,
                                             base, 8, "整段", started)
            path = write_part_midi(midi, os.path.join(args.out, "midi", "mix.mid"),
                                   bpm=detected_bpm)
            manifest["tracks"].append({
                "source": "mix",
                "label": "整段",
                "program": 1,
                "midi": path,
                "parts": describe_midi_file(path),
            })
        except Exception as error:
            log("整段扒谱失败：" + repr(error))
    elif any(t["source"] != "mix" for t in manifest["tracks"]):
        log("声部已全部扒完，跳过整段扒谱（总谱由声部合并得到）")

    # 4) 单声部主旋律：优先拿人声轨，没有就用整段音频
    if args.melody:
        try:
            progress(93, "抽主旋律（pYIN）…")
            source_wav = wav
            vocals_path = stem_paths.get("vocals") if stem_paths else None
            if vocals_path and os.path.isfile(vocals_path):
                source_wav = vocals_path
            melody_path = os.path.join(args.out, "midi", "melody.mid")
            os.makedirs(os.path.dirname(melody_path), exist_ok=True)
            _, melody_count = melody_from_audio(source_wav, melody_path, bpm=detected_bpm,
                                                program=73)
            manifest["tracks"].append({
                "source": "melody",
                "label": "主旋律",
                "program": 73,
                "midi": melody_path,
                "parts": describe_midi_file(melody_path),
            })
            log(f"主旋律：pYIN 切出 {melody_count} 个音")
        except Exception as error:
            log("抽主旋律失败：" + repr(error))

    if not manifest["tracks"]:
        print("##ERROR 一个声部都没扒出来（看上面的报错，通常是模型权重缺失或文件不是音频）",
              flush=True)
        raise SystemExit(1)
    manifest["seconds"] = round(time.time() - started, 1)
    manifest_path = args.manifest or os.path.join(args.out, "manifest.json")
    with open(manifest_path, "w", encoding="utf-8") as handle:
        json.dump(manifest, handle, ensure_ascii=False, indent=2)
    progress(100, "完成")
    return 0


def midi_output_needed(name, vocal):
    return True


if __name__ == "__main__":
    sys.exit(main())
