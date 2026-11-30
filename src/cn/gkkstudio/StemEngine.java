package cn.gkkstudio;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * 音频板块的"提取人声 / 提取伴奏"：调 engine/separate.py 跑 Demucs，
 * 直接产出音频文件（不是 MIDI）。
 */
final class StemEngine {

    /** 处理方式。 */
    enum Task {
        VOCALS("提取人声", "vocals"),
        INSTRUMENTAL("提取伴奏", "instrumental"),
        BOTH("人声 + 伴奏", "both"),
        PICKED("单独导出乐器…", "picked");

        final String label;
        final String flag;

        Task(String label, String flag) {
            this.label = label;
            this.flag = flag;
        }

        @Override
        public String toString() {
            return this.label;
        }
    }

    private final Path engineDirectory;
    private final Path ffmpeg;

    StemEngine(Path engineDirectory, Path ffmpeg) {
        this.engineDirectory = engineDirectory;
        this.ffmpeg = ffmpeg;
    }

    /** 引擎里的 python 解释器。 */
    Path python() {
        return this.engineDirectory.resolve("python").resolve("python.exe");
    }

    boolean ready() {
        return Files.isRegularFile(this.python())
                && Files.isRegularFile(this.engineDirectory.resolve("separate.py"));
    }

    /**
     * 处理一个文件。
     *
     * @param source  输入音频
     * @param output  输出目录
     * @param task    人声 / 伴奏 / 两者
     * @param format  wav / mp3 / flac
     * @param log     日志回调（可为 null）
     * @param progress 进度回调 0~100（可为 null）
     * @param cancel  取消标记（可为 null）
     * @return 生成的文件列表
     */
    List<Path> run(Path source, Path output, Task task, String format,
                   BiConsumer<Integer, String> progress, java.util.function.Consumer<String> log,
                   java.util.concurrent.atomic.AtomicBoolean cancel) throws Exception {
        return run(source, output, task, format, List.of(), false, progress, log, cancel);
    }

    /** 同上，但可以指定要导出的声部（多选）：vocals / drums / bass / guitar / piano / other / instrumental。 */
    List<Path> run(Path source, Path output, Task task, String format, List<String> stems,
                   BiConsumer<Integer, String> progress, java.util.function.Consumer<String> log,
                   java.util.concurrent.atomic.AtomicBoolean cancel) throws Exception {
        return run(source, output, task, format, stems, false, progress, log, cancel);
    }

    /** merge=true 时把 stems 里的声部相加成一份文件（<歌名>_自选乐器）。 */
    List<Path> run(Path source, Path output, Task task, String format, List<String> stems, boolean merge,
                   BiConsumer<Integer, String> progress, java.util.function.Consumer<String> log,
                   java.util.concurrent.atomic.AtomicBoolean cancel) throws Exception {
        if (!ready()) {
            throw new IllegalStateException("引擎缺少 separate.py 或 python，重装引擎文件即可");
        }
        Files.createDirectories(output);
        Path manifest = Files.createTempFile("format-workshop-stem-", ".json");
        List<String> command = new ArrayList<>(List.of(
                this.python().toString(),
                this.engineDirectory.resolve("separate.py").toString(),
                "--input", source.toAbsolutePath().toString(),
                "--out", output.toAbsolutePath().toString(),
                "--what", task.flag,
                "--format", format,
                "--ffmpeg", this.ffmpeg.toString(),
                "--manifest", manifest.toString()));
        if (stems != null && !stems.isEmpty()) {
            command.add("--stems");
            command.add(String.join(",", stems));
        }
        if (merge) {
            command.add("--merge");
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.environment().put("PYTHONIOENCODING", "utf-8");
        builder.environment().put("PYTHONWARNINGS", "ignore");
        Process process = builder.start();
        List<Path> outputs = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("##PROGRESS")) {
                    String[] pieces = line.split(" ", 3);
                    if (progress != null && pieces.length >= 2) {
                        try {
                            int percent = Integer.parseInt(pieces[1].trim());
                            progress.accept(percent, pieces.length > 2 ? pieces[2] : "");
                        } catch (NumberFormatException ignored) {
                            // 忽略
                        }
                    }
                } else if (line.startsWith("##LOG")) {
                    if (log != null) {
                        log.accept(line.substring(5).trim());
                    }
                } else if (line.startsWith("##ERROR")) {
                    throw new IllegalStateException(line.substring(7).trim());
                }
                if (cancel != null && cancel.get()) {
                    process.destroyForcibly();
                    break;
                }
            }
        }
        boolean finished = process.waitFor(4, TimeUnit.HOURS);
        if (!finished) {
            process.destroyForcibly();
            throw new IllegalStateException("分离超时");
        }
        if (cancel != null && cancel.get()) {
            return outputs;
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("分离进程异常结束（" + process.exitValue() + "）");
        }
        // 从 manifest 里读输出路径
        try {
            String json = Files.readString(manifest, StandardCharsets.UTF_8);
            int index = 0;
            while (true) {
                int found = json.indexOf("\"outputs\"", index);
                if (found < 0) {
                    break;
                }
                index = found + 9;
            }
            // outputs 是个对象：{"vocals": "路径", "instrumental": "路径"}
            int outputsAt = json.indexOf("\"outputs\"");
            if (outputsAt >= 0) {
                int brace = json.indexOf('{', outputsAt);
                int end = json.indexOf('}', brace);
                String body = json.substring(brace + 1, end);
                for (String piece : body.split(",")) {
                    int colon = piece.indexOf(':');
                    if (colon < 0) {
                        continue;
                    }
                    String value = piece.substring(colon + 1).trim().replaceAll("^\"|\"$", "");
                    value = value.replace("\\\\", "\\");
                    Path path = Path.of(value);
                    if (Files.isRegularFile(path)) {
                        outputs.add(path);
                    }
                }
            }
        } catch (Exception ignored) {
            // manifest 坏了也能靠目录扫描兜底
        }
        if (outputs.isEmpty()) {
            try (var stream = Files.list(output)) {
                stream.filter(path -> path.getFileName().toString().endsWith("." + format))
                        .filter(path -> path.getFileName().toString().contains("_"))
                        .forEach(outputs::add);
            }
        }
        Files.deleteIfExists(manifest);
        return outputs;
    }
}
