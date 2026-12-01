package cn.gkkstudio;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 扒谱引擎的 Java 端：调 {@code engine\transcribe.py}，把结果读成 {@link Score}。
 *
 * <p>引擎（Demucs 分离 + MT3 家族转写）全部在 Python 侧，这里只负责
 * 起进程、读进度、解析清单、再把每个声部的 MIDI 合成一张谱。
 */
final class ScoreEngine {

    /** 质量档位：对应不同的 MT3 权重。 */
    enum Quality {
        FAST("快速", "mr_mt3", "MR-MT3 · 快，约 4 倍速"),
        STANDARD("标准", "mt3_pytorch", "MT3-PyTorch · 准一些"),
        HIGH("最高", "yourmt3", "YourMT3 · 多乐器标注最好，最慢");

        final String label;
        final String model;
        final String note;

        Quality(String label, String model, String note) {
            this.label = label;
            this.model = model;
            this.note = note;
        }

        @Override
        public String toString() {
            return this.label + " · " + this.note;
        }
    }

    /** 只列出引擎目录里真的有权重的档位（模型没打包就不列出来，免得选了直接报错）。 */
    static java.util.List<Quality> available(Path engineDirectory) {
        java.util.List<Quality> list = new java.util.ArrayList<>();
        for (Quality quality : Quality.values()) {
            if (hasWeights(engineDirectory, quality.model)) {
                list.add(quality);
            }
        }
        if (list.isEmpty()) {
            list.add(Quality.FAST);
        }
        return list;
    }

    /** 权重在 models/mt3/<model>/ 下（MR-MT3 只要 mt3.pth，其他还要 config.json）。 */
    static boolean hasWeights(Path engineDirectory, String model) {
        if (engineDirectory == null) {
            return false;
        }
        Path dir = engineDirectory.resolve("models").resolve("mt3").resolve(model);
        if (!java.nio.file.Files.isDirectory(dir)) {
            return false;
        }
        boolean hasCheckpoint = false;
        boolean hasConfig = false;
        try (var stream = java.nio.file.Files.list(dir)) {
            for (Path path : stream.toList()) {
                String name = path.getFileName().toString().toLowerCase();
                if (name.endsWith(".pth") || name.endsWith(".pt") || name.endsWith(".bin")) {
                    hasCheckpoint = true;
                }
                if (name.equals("config.json")) {
                    hasConfig = true;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return hasCheckpoint && (hasConfig || "mr_mt3".equals(model));
    }

    /** 进度回调：百分比 + 说明。 */
    interface Listener {

        void progress(int percent, String message);
    }

    private static final Pattern PROGRESS = Pattern.compile("##PROGRESS\\s+(\\d+)\\s+(.*)");
    private static final Pattern LOG = Pattern.compile("##LOG\\s+(.*)");

    /** 认歌模式下的去噪档位：0 保留最多 / 1 平衡 / 2 更干净。 */
    volatile String melodyClean = "0";

    private final Path engineDirectory;
    private final Path ffmpeg;
    private final List<String> log = new ArrayList<>();
    /** 当前正在跑的引擎进程，取消时要连着子进程一起杀。 */
    private volatile Process currentProcess;

    ScoreEngine(Path engineDirectory, Path ffmpeg) {
        this.engineDirectory = engineDirectory;
        this.ffmpeg = ffmpeg;
    }

    List<String> logLines() {
        return List.copyOf(this.log);
    }

    /** 引擎在不在（python + 脚本 + 模型）。 */
    static String diagnose(Path engineDirectory) {
        if (engineDirectory == null || !Files.isDirectory(engineDirectory)) {
            return "没找到引擎目录";
        }
        Path python = engineDirectory.resolve("python").resolve("python.exe");
        if (!Files.isRegularFile(python)) {
            python = engineDirectory.resolve("python.exe");
        }
        if (!Files.isRegularFile(python)) {
            return "没找到 python.exe";
        }
        if (!Files.isRegularFile(engineDirectory.resolve("transcribe.py"))) {
            return "没找到 transcribe.py";
        }
        return null;
    }

    /**
     * 跑一次扒谱。
     *
     * @param source   音频文件
     * @param workDir  输出目录（引擎在这里写 wav / stems / midi / manifest.json）
     * @param quality  质量档
     * @param stems    分离几个声部：0 / 2 / 4 / 6
     * @param threads  线程数，0 表示自动
     * @param keepVocal 是否保留人声轨
     * @param listener 进度
     */
    Result run(Path source, Path workDir, Quality quality, int stems, int threads, boolean keepVocal,
            Listener listener) throws Exception {
        return run(source, workDir, quality, stems, threads, keepVocal, false, listener);
    }

    /** melody=true 时让引擎顺便用 pYIN 抽一条主旋律；pureMusic=true 时再写一份 instrumental.wav。 */
    Result run(Path source, Path workDir, Quality quality, int stems, int threads, boolean keepVocal,
            boolean melody, Listener listener) throws Exception {
        return run(source, workDir, quality, stems, threads, keepVocal, melody, false, listener);
    }

    Result run(Path source, Path workDir, Quality quality, int stems, int threads, boolean keepVocal,
            boolean melody, boolean pureMusic, Listener listener) throws Exception {
        return run(source, workDir, quality, stems, threads, keepVocal, melody, pureMusic, false, listener);
    }

    /** songMode=true 时只分离人声、只跟一条主旋律（认歌模式，不需要 MT3）。 */
    Result run(Path source, Path workDir, Quality quality, int stems, int threads, boolean keepVocal,
            boolean melody, boolean pureMusic, boolean songMode, Listener listener) throws Exception {
        Path python = this.engineDirectory.resolve("python").resolve("python.exe");
        if (!Files.isRegularFile(python)) {
            python = this.engineDirectory.resolve("python.exe");
        }
        if (!Files.isRegularFile(python)) {
            throw new IllegalStateException("扒谱引擎没装好：缺少 python.exe");
        }
        Files.createDirectories(workDir);
        Path manifest = workDir.resolve("manifest.json");
        List<String> command = new ArrayList<>();
        command.add(python.toString());
        command.add(this.engineDirectory.resolve("transcribe.py").toString());
        command.add("--input");
        command.add(source.toAbsolutePath().toString());
        command.add("--out");
        command.add(workDir.toAbsolutePath().toString());
        command.add("--model");
        command.add(quality.model);
        command.add("--stems");
        command.add(String.valueOf(stems));
        command.add("--threads");
        command.add(String.valueOf(Math.max(0, threads)));
        command.add("--vocal");
        command.add(keepVocal ? "on" : "off");
        if (melody) {
            command.add("--melody");
        }
        if (pureMusic) {
            command.add("--instrumental-audio");
        }
        if (songMode) {
            command.add("--melody-only");
            command.add("--melody-clean");
            command.add(this.melodyClean);
        }
        command.add("--manifest");
        command.add(manifest.toAbsolutePath().toString());
        if (this.ffmpeg != null && Files.isRegularFile(this.ffmpeg)) {
            command.add("--ffmpeg");
            command.add(this.ffmpeg.toAbsolutePath().toString());
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(this.engineDirectory.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("PYTHONIOENCODING", "utf-8");
        builder.environment().put("PYTHONWARNINGS", "ignore");
        builder.environment().put("HF_ENDPOINT", "https://hf-mirror.com");
        Process process = builder.start();
        this.currentProcess = process;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher progress = PROGRESS.matcher(line);
                if (progress.find()) {
                    listener.progress(Integer.parseInt(progress.group(1)), progress.group(2));
                    continue;
                }
                Matcher note = LOG.matcher(line);
                if (note.find()) {
                    this.log.add(note.group(1));
                    continue;
                }
                if (!line.isBlank()) {
                    this.log.add(line);
                }
            }
        }
        boolean exited = process.waitFor(24, TimeUnit.HOURS);
        this.currentProcess = null;
        if (!exited) {
            process.destroyForcibly();
            throw new IllegalStateException("扒谱超时");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("扒谱失败（退出码 " + process.exitValue() + "）：" + lastLines(3));
        }
        if (!Files.isRegularFile(manifest)) {
            throw new IllegalStateException("引擎没写出清单：" + manifest);
        }
        return read(manifest, workDir);
    }

    /** 取消：杀整个进程树（python 会再拉起 ffmpeg 之类）。 */
    void cancel() {
        Process process = this.currentProcess;
        if (process == null) {
            return;
        }
        try {
            new ProcessBuilder("taskkill", "/f", "/t", "/pid", String.valueOf(process.pid()))
                    .redirectErrorStream(true).start().waitFor();
        } catch (Exception exception) {
            this.log.add("结束引擎进程失败：" + exception.getMessage());
        }
        process.destroyForcibly();
        this.currentProcess = null;
    }

    private String lastLines(int count) {
        int from = Math.max(0, this.log.size() - count);
        return String.join(" / ", this.log.subList(from, this.log.size()));
    }

    // ------------------------------------------------------------------ 清单

    /** 引擎产出的结果：一条轨 = 一个声部。 */
    record Track(String source, String label, int program, Path midi, int noteCount) {
    }

    record Result(Map<String, Path> stems, List<Track> tracks, double seconds,
                  Path instrumental) {

        /** 把各声部 MIDI 合成一张谱；{@code mergeTo <= 0} 表示不合并。 */
        /** 带主旋律开关的版本：melodyOnly 时压成一条单声部旋律。 */
    Score toScore(int mergeTo, boolean includeVocals, boolean melodyOnly) {
        Score score = toScore(mergeTo, includeVocals);
        if (!melodyOnly) {
            return score;
        }
        // 引擎已经给了"编曲骨架"（旋律+贝斯+和弦+鼓）：整套就是要的结果，别再抽旋律
        for (Score.Part part : score.parts) {
            if (part.name != null && part.name.contains("编曲骨架")) {
                return score;
            }
        }
        // 只给了"主旋律"：直接用那一条
        List<Score.Part> engineMelody = new ArrayList<>();
        for (Score.Part part : score.parts) {
            if (part.name != null && part.name.startsWith("主旋律")) {
                engineMelody.add(part);
            }
        }
        if (!engineMelody.isEmpty()) {
            Score only = new Score();
            only.resolution = score.resolution;
            only.bpm = score.bpm;
            only.parts.addAll(engineMelody);
            return only;
        }
        // 有人声轨就只从人声轨里抽旋律（人声通常就是主旋律），否则从整首里抽
        Score source = score;
        List<Score.Part> vocals = new ArrayList<>();
        for (Score.Part part : score.parts) {
            if (part.name != null && part.name.startsWith("人声")) {
                vocals.add(part);
            }
        }
        if (!vocals.isEmpty()) {
            Score onlyVocals = new Score();
            onlyVocals.resolution = score.resolution;
            onlyVocals.bpm = score.bpm;
            onlyVocals.parts.addAll(vocals);
            source = onlyVocals;
        }
        Score melody = Melody.extract(source);
        return melody.parts.isEmpty() ? score : melody;
    }

    Score toScore(int mergeTo, boolean includeVocals) {
            Score score = new Score();
            score.resolution = 480;
            List<Track> kept = new ArrayList<>();
            for (Track track : this.tracks) {
                if (!includeVocals && "vocals".equals(track.source())) {
                    continue;
                }
                kept.add(track);
            }
            kept.sort(Comparator.comparingInt((Track track) -> track.noteCount()).reversed());
            if (mergeTo > 0 && kept.size() > mergeTo) {
                kept = new ArrayList<>(kept.subList(0, mergeTo - 1));
                kept.add(new Track("other", "其他（已合并）", 49, null, 0));
            }
            for (Track track : kept) {
                if (track.midi() == null) {
                    continue;
                }
                Score single;
                try {
                    single = Score.load(track.midi());
                } catch (Exception exception) {
                    continue;
                }
                if (single.parts.isEmpty()) {
                    continue;
                }
                // MT3 在同一段里常常识别出多种乐器（钢琴/吉他/贝斯/鼓…）。
                // 以前是把它们全并成声部那一条 Part，音色取声部默认值（多数是钢琴），
                // 于是"什么乐器都变钢琴"。现在每个乐器各留一条，音色号原样保留。
                if (single.parts.size() == 1) {
                    Score.Part source = single.parts.get(0);
                    Score.Part part = new Score.Part(track.label(), source.program);
                    part.isDrum = source.isDrum;
                    part.notes.addAll(source.notes);
                    if (!part.notes.isEmpty()) {
                        score.parts.add(part);
                    }
                    continue;
                }
                for (Score.Part source : single.parts) {
                    String label = track.label() + " · " + InstrumentTable.displayName(source.program);
                    Score.Part part = new Score.Part(label, source.program);
                    part.isDrum = source.isDrum;
                    part.notes.addAll(source.notes);
                    if (!part.notes.isEmpty()) {
                        score.parts.add(part);
                    }
                }
            }
            score.sortNotes();
            return score;
        }
    }

    /** 读清单；顺便把每个声部 MIDI 的音符数数一遍。 */
    private Result read(Path manifest, Path workDir) throws Exception {
        String json = Files.readString(manifest, StandardCharsets.UTF_8);
        Map<String, Path> stems = new LinkedHashMap<>();
        List<Track> tracks = new ArrayList<>();
        double seconds = 0;
        // 手写一个够用的解析：只认我们已经写出去的固定结构，避免引入 JSON 依赖
        SecondsHolder holder = new SecondsHolder();
        Parser parser = new Parser(json, stems, tracks, holder);
        parser.parse();
        seconds = holder.value;
        Path instrumental = workDir.resolve("instrumental.wav");
        return new Result(stems, tracks, seconds,
                Files.isRegularFile(instrumental) ? instrumental : null);
    }

    private static final class SecondsHolder {

        double value = 0;
    }

    /**
     * 极简 JSON 解析：只处理引擎写出的 manifest（对象/数组/字符串/数字）。
     * 没有外部依赖，够用就行。
     */
    private static final class Parser {

        private final String text;
        private final Map<String, Path> stems;
        private final List<Track> tracks;
        private final SecondsHolder seconds;
        private int index;

        Parser(String text, Map<String, Path> stems, List<Track> tracks, SecondsHolder seconds) {
            this.text = text;
            this.stems = stems;
            this.tracks = tracks;
            this.seconds = seconds;
        }

        void parse() {
            Object root = value();
            if (root instanceof Map<?, ?> map) {
                Object secondsValue = map.get("seconds");
                if (secondsValue instanceof Double number) {
                    this.seconds.value = number;
                }
                Object stemsValue = map.get("stems");
                if (stemsValue instanceof Map<?, ?> stemMap) {
                    for (Map.Entry<?, ?> entry : stemMap.entrySet()) {
                        this.stems.put(String.valueOf(entry.getKey()),
                                Path.of(String.valueOf(entry.getValue())));
                    }
                }
                Object tracksValue = map.get("tracks");
                if (tracksValue instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> track) {
                            String source = String.valueOf(track.get("source"));
                            String label = String.valueOf(track.get("label"));
                            int program = track.get("program") instanceof Double number
                                    ? (int) number.doubleValue() - 1 : 0;
                            Path midi = track.get("midi") == null ? null
                                    : Path.of(String.valueOf(track.get("midi")));
                            int notes = 0;
                            Object parts = track.get("parts");
                            if (parts instanceof List<?> partList) {
                                for (Object part : partList) {
                                    if (part instanceof Map<?, ?> entry && entry.get("noteCount") instanceof Double count) {
                                        notes += (int) count.doubleValue();
                                    }
                                }
                            }
                            this.tracks.add(new Track(source, label, program, midi, notes));
                        }
                    }
                }
            }
        }

        private Object value() {
            skip();
            if (this.index >= this.text.length()) {
                return null;
            }
            char current = this.text.charAt(this.index);
            return switch (current) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<>();
            this.index++;
            while (this.index < this.text.length()) {
                skip();
                if (this.text.charAt(this.index) == '}') {
                    this.index++;
                    return map;
                }
                String key = string();
                skip();
                this.index++; // ':'
                map.put(key, value());
                skip();
                if (this.index < this.text.length() && this.text.charAt(this.index) == ',') {
                    this.index++;
                }
            }
            return map;
        }

        private List<Object> array() {
            List<Object> list = new ArrayList<>();
            this.index++;
            while (this.index < this.text.length()) {
                skip();
                if (this.text.charAt(this.index) == ']') {
                    this.index++;
                    return list;
                }
                list.add(value());
                skip();
                if (this.index < this.text.length() && this.text.charAt(this.index) == ',') {
                    this.index++;
                }
            }
            return list;
        }

        private String string() {
            StringBuilder builder = new StringBuilder();
            this.index++;
            while (this.index < this.text.length()) {
                char current = this.text.charAt(this.index++);
                if (current == '\\') {
                    char next = this.text.charAt(this.index++);
                    switch (next) {
                        case 'n' -> builder.append('\n');
                        case 't' -> builder.append('\t');
                        case 'r' -> builder.append('\r');
                        case 'u' -> {
                            builder.append((char) Integer.parseInt(this.text.substring(this.index, this.index + 4), 16));
                            this.index += 4;
                        }
                        default -> builder.append(next);
                    }
                } else if (current == '"') {
                    break;
                } else {
                    builder.append(current);
                }
            }
            return builder.toString();
        }

        private Object number() {
            int start = this.index;
            while (this.index < this.text.length()
                    && "-+.eE0123456789".indexOf(this.text.charAt(this.index)) >= 0) {
                this.index++;
            }
            String raw = this.text.substring(start, this.index);
            if (raw.isEmpty()) {
                this.index++;
                return null;
            }
            try {
                return Double.valueOf(raw);
            } catch (NumberFormatException exception) {
                return null;
            }
        }

        private Object literal(String word, Object value) {
            this.index += word.length();
            return value;
        }

        private void skip() {
            while (this.index < this.text.length()
                    && Character.isWhitespace(this.text.charAt(this.index))) {
                this.index++;
            }
        }
    }

    /** 导出：按扩展名把谱写成对应格式（midi / musicxml / abc / ly / txt）。 */
    static void export(Score score, Path directory, String baseName, String title, int mergeTo,
            boolean includeVocals, Consumer<String> reporter) throws Exception {
        Score target = mergeTo > 0 && score.nonEmpty().size() > mergeTo
                ? merge(score, mergeTo) : score;
        for (String extension : new String[]{"mid", "musicxml", "abc", "ly", "txt"}) {
            Path file = directory.resolve(baseName + "." + extension);
            ScoreExport.write(target, file, title);
            reporter.accept(file.getFileName() + "（" + Files.size(file) + " 字节）");
        }
    }

    private static Score merge(Score score, int mergeTo) {
        Score result = new Score();
        result.resolution = score.resolution;
        result.bpm = score.bpm;
        result.beatsPerBar = score.beatsPerBar;
        result.beatUnit = score.beatUnit;
        List<Score.Part> parts = new ArrayList<>(score.nonEmpty());
        parts.sort(Comparator.comparingInt((Score.Part part) -> part.notes.size()).reversed());
        List<Score.Part> kept = new ArrayList<>(parts.subList(0, Math.max(1, mergeTo - 1)));
        Score.Part rest = new Score.Part("其他乐器（合并）", 49);
        for (Score.Part part : parts.subList(Math.max(1, mergeTo - 1), parts.size())) {
            rest.notes.addAll(part.notes);
        }
        result.parts.addAll(kept);
        if (!rest.notes.isEmpty()) {
            result.parts.add(rest);
        }
        result.sortNotes();
        return result;
    }

    /** 文件名里带上每个轨的乐器名（用户要求：轨的文件名都标乐器）。 */
    static String trackFileName(Score.Part part) {
        String safe = part.name.replaceAll("[\\\\/:*?\"<>|]", "_");
        return String.format(Locale.ROOT, "%03d_%s_GM%02d", part.program + 1,
                InstrumentTable.displayName(part.program), part.program + 1).replaceFirst("^", safe + "_");
    }
}
