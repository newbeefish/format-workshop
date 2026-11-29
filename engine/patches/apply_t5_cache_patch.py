"""把 vendored t5.py 改成能接 Cache 对象（可重复执行，幂等）。"""
import io
import os
import sys

PATH = sys.argv[1] if len(sys.argv) > 1 else \
    r"C:\Users\Administrator\AppData\Local\Programs\格式作坊\app\engine\site-packages\mt3_infer\models\mr_mt3\t5.py"

with io.open(PATH, encoding="utf-8") as handle:
    text = handle.read()

changed = []


def replace(old, new, label):
    global text
    if new in text:
        return
    if old not in text:
        print(f"跳过（锚点不在）：{label}")
        return
    text = text.replace(old, new)
    changed.append(label)


# A. block 调用参数名：4.x 用 past_key_value
replace(
    "                    past_key_values=past_key_value,\n                    use_cache=use_cache,",
    "                    past_key_value=past_key_value,\n                    use_cache=use_cache,",
    "A 参数名 past_key_value",
)

# B. 循环：Cache 对象整份传给每层
replace(
    "        for i, (layer_module, past_key_value) in enumerate(zip(self.block, past_key_values)):",
    "        cache_object = past_key_values if (past_key_values is not None and hasattr(past_key_values, \"update\")) else None\n"
    "        for i, layer_module in enumerate(self.block):\n"
    "            if cache_object is not None:\n"
    "                past_key_value = cache_object\n"
    "            elif past_key_values is not None:\n"
    "                past_key_value = past_key_values[i]\n"
    "            else:\n"
    "                past_key_value = None",
    "B 循环传缓存对象",
)

# C. 解包偏移：use_cache 时 block 返回 (hidden, presents, pos_bias, ...)
replace(
    "            hidden_states = layer_outputs[0]\n"
    "            present_key_value_state = None  # Cache handled internally by transformers 4.44+\n"
    "\n"
    "            if len(layer_outputs) > 1:\n"
    "                position_bias = layer_outputs[1]\n"
    "            if self.is_decoder and encoder_hidden_states is not None and len(layer_outputs) > 2:\n"
    "                encoder_decoder_position_bias = layer_outputs[2]",
    "            hidden_states = layer_outputs[0]\n"
    "            offset = 1\n"
    "            if use_cache:\n"
    "                present_key_value_state = layer_outputs[1]\n"
    "                present_key_value_states = present_key_value_states + (present_key_value_state,)\n"
    "                offset = 2\n"
    "            else:\n"
    "                present_key_value_state = None\n"
    "\n"
    "            if len(layer_outputs) > offset:\n"
    "                position_bias = layer_outputs[offset]\n"
    "                offset += 1\n"
    "            if self.is_decoder and encoder_hidden_states is not None and len(layer_outputs) > offset:\n"
    "                encoder_decoder_position_bias = layer_outputs[offset]",
    "C 解包偏移",
)

# D. 历史长度：兼容 Cache 对象
replace(
    "        mask_seq_length = past_key_values[0][0].shape[2] + \\\n"
    "            seq_length if past_key_values is not None else seq_length\n"
    "        past_key_values_length = past_key_values[0][0].shape[2] if past_key_values is not None else 0",
    "        past_key_values_length = 0\n"
    "        if past_key_values is not None:\n"
    "            try:\n"
    "                past_key_values_length = int(past_key_values.get_seq_length())\n"
    "            except Exception:\n"
    "                try:\n"
    "                    past_key_values_length = int(past_key_values[0][0].shape[2])\n"
    "                except Exception:\n"
    "                    past_key_values_length = 0\n"
    "        mask_seq_length = past_key_values_length + seq_length",
    "D 缓存长度",
)

if changed:
    with io.open(PATH, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)
    print("已修改：", ", ".join(changed))
else:
    print("已是目标状态，无需修改")
