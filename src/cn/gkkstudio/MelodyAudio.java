package cn.gkkstudio;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 把旋律"弹"成音频，再和伴奏混成一首纯音乐。
 *
 * 用的是自带的简易加法合成器：正弦基波 + 少量谐波 + ADSR 包络 + 轻微颤音。
 * 不依赖任何音频设备，纯计算，跑在哪个机器上结果都一样。
 */
final class MelodyAudio {

    /** 音色：决定谐波配比和包络。 */
    enum Timbre {
        FLUTE("长笛", new double[]{1.0, 0.18, 0.06, 0.02}, 0.05, 0.12, 0.6, 0.18),
        VIOLIN("小提琴", new double[]{1.0, 0.55, 0.32, 0.18, 0.10}, 0.10, 0.16, 0.75, 0.22),
        PIANO("钢琴", new double[]{1.0, 0.45, 0.22, 0.12, 0.06, 0.03}, 0.005, 0.55, 0.35, 0.15),
        SYNTH("合成器", new double[]{1.0, 0.70, 0.45, 0.28, 0.16, 0.09}, 0.02, 0.20, 0.70, 0.20),
        VOICE("人声合唱", new double[]{1.0, 0.30, 0.22, 0.10, 0.05}, 0.06, 0.14, 0.62, 0.20);

        final String label;
        final double[] harmonics;
        final double attack;
        final double release;
        final double sustain;
        final double vibrato;

        Timbre(String label, double[] harmonics, double attack, double release,
               double sustain, double vibrato) {
            this.label = label;
            this.harmonics = harmonics;
            this.attack = attack;
            this.release = release;
            this.sustain = sustain;
            this.vibrato = vibrato;
        }

        @Override
        public String toString() {
            return this.label;
        }
    }

    private static final int SAMPLE_RATE = 44100;

    private MelodyAudio() {
    }

    /** 把旋律渲染成单声道 float 采样。 */
    static float[] render(Score melody, double totalSeconds, Timbre timbre) {
        int frames = Math.max(1, (int) Math.ceil(totalSeconds * SAMPLE_RATE));
        float[] buffer = new float[frames];
        double tempo = melody.bpm > 0 ? melody.bpm : 120.0;
        double secondsPerTick = 60.0 / (tempo * 480.0);
        double maxAmplitude = 0;
        for (Score.Part part : melody.parts) {
            for (Score.Note note : part.notes) {
                double start = note.start() * secondsPerTick;
                double duration = Math.max(0.06, note.duration() * secondsPerTick);
                int from = (int) Math.max(0, Math.round(start * SAMPLE_RATE));
                int to = (int) Math.min(frames, Math.round((start + duration) * SAMPLE_RATE));
                if (to <= from) {
                    continue;
                }
                double frequency = 440.0 * Math.pow(2.0, (note.pitch() - 69) / 12.0);
                double gain = Math.max(0.15, note.velocity() / 127.0) * 0.32;
                maxAmplitude = Math.max(maxAmplitude, gain);
                int length = to - from;
                int attackFrames = Math.max(1, (int) (timbre.attack * SAMPLE_RATE));
                int releaseFrames = Math.max(1, (int) (timbre.release * SAMPLE_RATE));
                for (int index = 0; index < length; index++) {
                    double time = index / (double) SAMPLE_RATE;
                    double envelope;
                    if (index < attackFrames) {
                        envelope = index / (double) attackFrames;
                    } else if (index > length - releaseFrames) {
                        envelope = Math.max(0.0,
                                (length - index) / (double) releaseFrames) * timbre.sustain
                                + (1 - timbre.sustain) * Math.max(0.0,
                                (length - index) / (double) releaseFrames);
                        envelope = Math.max(0.0, envelope);
                    } else {
                        envelope = timbre.sustain + (1 - timbre.sustain) * 0.55;
                    }
                    double vibrato = 1.0 + timbre.vibrato * 0.01
                            * Math.sin(2 * Math.PI * 5.2 * time);
                    double phase = 2 * Math.PI * frequency * vibrato * time;
                    double sample = 0;
                    for (int harmonic = 0; harmonic < timbre.harmonics.length; harmonic++) {
                        sample += timbre.harmonics[harmonic]
                                * Math.sin(phase * (harmonic + 1));
                    }
                    buffer[from + index] += (float) (sample * envelope * gain);
                }
            }
        }
        // 防止叠加后削波
        float peak = 0;
        for (float value : buffer) {
            peak = Math.max(peak, Math.abs(value));
        }
        if (peak > 0.9f) {
            float scale = 0.9f / peak;
            for (int index = 0; index < buffer.length; index++) {
                buffer[index] *= scale;
            }
        }
        return buffer;
    }

    /** 把旋律轨渲染成 wav。 */
    static Path renderToWav(Score melody, double totalSeconds, Timbre timbre, Path target)
            throws Exception {
        float[] samples = render(melody, totalSeconds, timbre);
        writeMono(target, samples);
        return target;
    }

    /** 把伴奏和旋律按比例混成一首，旋律默认压低一点免得盖住伴奏。 */
    static Path mix(Path instrumental, Path melodyWav, Path target, double melodyGain)
            throws Exception {
        float[] backing = readMono(instrumental);
        float[] melody = readMono(melodyWav);
        int frames = Math.max(backing.length, melody.length);
        float[] mixed = new float[frames];
        for (int index = 0; index < frames; index++) {
            float left = index < backing.length ? backing[index] : 0f;
            float right = index < melody.length ? (float) (melody[index] * melodyGain) : 0f;
            mixed[index] = left + right;
        }
        float peak = 0;
        for (float value : mixed) {
            peak = Math.max(peak, Math.abs(value));
        }
        if (peak > 0.98f) {
            float scale = 0.98f / peak;
            for (int index = 0; index < frames; index++) {
                mixed[index] *= scale;
            }
        }
        writeMono(target, mixed);
        return target;
    }

    /** 读任意 wav，转成 44.1k 单声道 float（不够长就补零）。 */
    private static float[] readMono(Path source) throws Exception {
        try (AudioInputStream input = AudioSystem.getAudioInputStream(source.toFile())) {
            AudioFormat format = input.getFormat();
            float rate = format.getSampleRate();
            int channels = Math.max(1, format.getChannels());
            byte[] raw = input.readAllBytes();
            boolean wide = format.getSampleSizeInBits() > 16;
            int bytesPerSample = wide ? 3 : 2;
            int frameSize = bytesPerSample * channels;
            int frames = raw.length / Math.max(1, frameSize);
            float[] result = new float[frames];
            for (int index = 0; index < frames; index++) {
                int offset = index * frameSize;
                double sum = 0;
                for (int channel = 0; channel < channels; channel++) {
                    int position = offset + channel * bytesPerSample;
                    int value;
                    if (wide) {
                        value = ((raw[position] & 0xFF) << 8) | ((raw[position + 1] & 0xFF) << 16)
                                | ((raw[position + 2] & 0xFF) << 24);
                        value >>= 8;
                        sum += value / 8388608.0;
                    } else {
                        value = (short) ((raw[position] & 0xFF) | (raw[position + 1] << 8));
                        sum += value / 32768.0;
                    }
                }
                result[index] = (float) (sum / channels);
            }
            if (Math.abs(rate - SAMPLE_RATE) < 1) {
                return result;
            }
            // 简单线性重采样到 44.1k
            int target = Math.max(1, (int) Math.round(result.length * SAMPLE_RATE / rate));
            float[] resampled = new float[target];
            for (int index = 0; index < target; index++) {
                double sourceIndex = index * rate / SAMPLE_RATE;
                int low = (int) Math.floor(sourceIndex);
                int high = Math.min(result.length - 1, low + 1);
                double fraction = sourceIndex - low;
                resampled[index] = (float) (result[Math.min(low, result.length - 1)] * (1 - fraction)
                        + result[high] * fraction);
            }
            return resampled;
        }
    }

    private static void writeMono(Path target, float[] samples) throws Exception {
        Files.createDirectories(target.getParent() == null ? Path.of(".") : target.getParent());
        byte[] raw = new byte[samples.length * 2];
        for (int index = 0; index < samples.length; index++) {
            int value = Math.max(-32768, Math.min(32767, Math.round(samples[index] * 32767f)));
            raw[index * 2] = (byte) (value & 0xFF);
            raw[index * 2 + 1] = (byte) ((value >> 8) & 0xFF);
        }
        AudioFormat format = new AudioFormat(SAMPLE_RATE, 16, 1, true, false);
        try (AudioInputStream stream = new AudioInputStream(
                new ByteArrayInputStream(raw), format, samples.length)) {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, target.toFile());
        }
    }
}
