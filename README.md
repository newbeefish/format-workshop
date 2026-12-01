# 格式作坊 · Format Workshop

> 当前版本 **2.4.0** · [下载安装包（134 MB）](https://github.com/newbeefish/format-workshop/releases/latest)

一个纯本地运行的 Windows 图形化格式转换工具。界面 Java Swing + FlatLaf 手写（紫色主题），
内核走 **FFmpeg**，另外内置酷狗 / 网易云 / QQ 音乐加密格式的解密能力。

**不联网、不上传、不覆盖原文件。** 拖进去就能转，认不出格式也没关系——程序会自己探一下。

![截图](docs/screenshot.png)

---

## 2.4.0 和 2.3 的区别（重点）

### 一、「扒谱」板块换成了「搜 MIDI」

2.3 那个板块想做的是**从音频里转出 MIDI**：分离声部 → 跟踪音高 → 拼编曲骨架。
这条路走了很久，结论是**开源模型到不了"一耳朵听出来"的程度**——能出旋律线，但不像人编的。

2.4.0 直接换了个思路：**不自己转，去网上找现成的**。

| | 2.3 | 2.4.0 |
|---|---|---|
| 板块名 | 扒谱（音频转 MIDI） | **搜 MIDI** |
| 做法 | 本地分离 + 音高跟踪 + 编曲 | 内置搜索器，找网上现成的人编 MIDI |
| 输入 | 拖歌 → 等几分钟 | 输歌名/作者 → 秒出结果 |
| 效果 | 能听出是哪首歌 | **直接是原编曲** |
| 可编辑 | 五线谱/简谱/ABC/吉他谱导出 | 下载 .mid，任何 DAW 都能改 |

搜的是 [BitMidi](https://bitmidi.com)，支持：

- 输**歌名**或**作者**搜索，结果按匹配度排序
- **拖歌曲文件进来自动搜**（读音频标签里的 作者 + 标题）
- 选中一条 → 下载到 `output` 目录

### 二、安装包从 500 MB 降到 **134 MB**

本地转写那一套全删了：

| 删掉的东西 | 大小 |
|---|---|
| PyTorch + Demucs + librosa 等 Python 依赖 | 1308 MB |
| Demucs 权重、6 声部分离模型、MT3 权重 | 308 MB |
| 转写脚本（transcribe / separate / melody / spectral…） | 十几个 .py |

**代价**：音频板块的「人声 / 伴奏 / 分轨」功能没了（它依赖 Demucs）。

### 三、显卡：从"能编就行"到"先试再说"

2.3 的显卡编码是"看 ffmpeg 里有没有这个编码器"，但有名字不等于能跑。

2.4.0 改成**真跑一小段再下结论**，并且补上了硬件**解码**：

| 能力 | 2.3 | 2.4.0 |
|---|---|---|
| 硬件**编码**（NVENC/QSV/AMF） | 按列表猜 | 试编码，通过才启用 |
| 硬件**解码**（d3d11va/dxva2/cuda） | 无 | **新增**，试解码通过才用 |
| 显卡不可用时 | `-hwaccel auto` 可能让转换失败 | **自动退回软件解码**，转换照常完成 |

实测（GTX 750 Ti / Maxwell / 驱动 32.0.15.8266）：

```
硬件编码：nvenc / qsv / amf 全部不可用（驱动不支持新版 NVENC API）
硬件解码：d3d11va ✅  dxva2 ✅  cuda ✅
```

也就是说：**老卡用不了硬编，但能用硬解**；两者都不行时安静地走 CPU，不会报错中断。

### 四、其余板块保持不变

图片 24 种输出、视频 16 容器 × 11 编码、音频 25 种、杂项 31 个操作，全部和 2.3 一致。

---

## 四个板块

| 板块 | 能做什么 | 数量 |
|---|---|---|
| 图片 | 换格式、改尺寸、压体积；同格式直接复制；HEIC/HEIF 支持 | 输出 24 种 |
| 视频 | 换容器、换编码、改分辨率；不想转码就只换壳；可用显卡 | 16 容器 × 11 编码 |
| 音频 | 换格式；换容器不重编码；自动解密音乐平台加密格式 | 输出 25 种 |
| **搜 MIDI** | 按歌名/作者搜现成人编 MIDI，拖歌自动搜 | BitMidi |
| 杂项 | 压缩打包、PDF / 图片互转、图片伪装、哈希 / Base64 / 二维码 / 改名、汇编 / ISO / APK | 31 个操作 |

---

## 图片

- **输入**：FFmpeg 能解的都能收（jpg / png / webp / gif / bmp / tif / ico / tga / psd / dds / exr / heic / heif / avif …）；
  扩展名不认识时现场用 `ffmpeg -i` 探一下
- **HEIC / HEIF**：FFmpeg 本身不解，程序先调内置 `heif-dec.exe` 转 PNG 再处理
- **输出 24 种**：PNG、JPG、WEBP、BMP、TIFF、TGA、PPM、PGM、PBM、PCX、EXR、HDR、JP2、J2K、DPX、QOI、SGI、SUN、XBM、PAM、PFM、AVIF…
  （列表是启动时读 `ffmpeg -encoders` 过滤的，本机写不出来的不会出现）
- **尺寸**：原尺寸 / 最大边 1920 / 1280 / 800 / 缩小一半（只缩不放，保持比例）
- **画质**：高质量 / 标准 / 小体积
- **同格式直接复制**：目标格式与源相同且没改尺寸时，直接拷文件，不重新压

## 视频

- **16 种容器**：mp4 / mkv / mov / avi / webm / flv / ts / m4v / wmv / mpg / ogv / 3gp / mts / m2ts / gif / 原样
- **11 种编码**：H.264 / H.265 / AV1 / VP9 / VP8 / MPEG-4 / MPEG-2 / ProRes / DNxHD / 原样复制 / 显卡
- **只换壳不重编码**：容器兼容时直接 `-c copy`，几秒完成且无损
- **显卡**：探测可用的硬件编码器；没有则走 CPU；解码同理

## 音频

- **输出 25 种**：mp3 / flac / wav / aac / m4a / ogg / opus / ape / wma / alac / aiff / amr / ac3 / dts / mka / m4b…
- **换容器不重编码**：mp3→mka、flac→mka 这类直接 `-c copy`
- **加密格式解密**：酷狗 `.kgm` / `.kgma`，网易云 `.ncm`，QQ 音乐 `.mflac` / `.mgg`
- 有损转无损会提醒：音质不会变好

## 搜 MIDI

- 输入框打歌名或作者 → 搜索 → 列表里选一条 → 下载
- 拖歌曲文件进板块 → 自动读标签（作者 + 标题）→ 自动搜索
- 下载的文件进 `output` 目录
- 一个按钮打开输出文件夹

> 说明：BitMidi 上的 MIDI 是用户上传的他人编曲，版权归原作者。仅供个人学习使用。

## 杂项（31 个操作）

- **压缩打包**：ZIP / 7Z / TAR / GZ / BZ2 / XZ / ZSTD / ZPAQ
- **PDF / 图片互转**、PDF 合并拆分
- **图片伪装**：图片 + 文件合成"双面文件"（改扩展名能同时打开）
- **哈希 / Base64 / 二维码 / 批量改名**
- **汇编 / ISO / APK 相关工具**

---

## 技术实现

- **界面**：Java 25 + Swing + FlatLaf，纯手写布局，紫色玻璃拟态主题
- **内核**：FFmpeg（内置 Windows 构建），全部本地执行
- **打包**：jpackage + 7z 单文件自解压安装器（134 MB）
- **运行环境**：Windows 10 / 11 x64，无需安装 Java

## 构建

```
jpackage --type app-image --name 格式作坊 --app-version 2.4.0 \
  --input installer-input --main-jar GkkAudioStudio.jar \
  --main-class cn.gkkstudio.GkkMp3App --icon format-converter.ico
```

## 许可

GPL-3.0