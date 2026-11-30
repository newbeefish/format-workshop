package cn.gkkstudio;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 从一张多声部谱里抽一条"主旋律"（单声部）。
 *
 * 思路很简单，但对"想认出这首歌"够用：按时间顺序扫，同一起点取最高的音（旋律一般在最上面），
 * 重叠的伴奏音丢掉；太短的碎音也丢，减少 MT3 的噪点。
 * 音高单位是 tick（{@link Score.Note#start()} / {@link Score.Note#duration()}）。
 */
final class Melody {

    /** 太短的音直接丢（秒）。 */
    private static final double MIN_LENGTH_SECONDS = 0.035;
    /** 允许的轻微重叠（秒）。 */
    private static final double TOLERANCE_SECONDS = 0.05;
    /** 两个音之间小于这个间隙就当作连奏，把前一个音延过去（旋律听着不再"缺音"）。 */
    private static final double FILL_GAP_SECONDS = 0.2;
    /** 同一个 60ms 窗口里只留最高的那个音（琶音/装饰音不当作旋律）。 */
    private static final double ONSET_WINDOW_SECONDS = 0.06;

    // 常用音色（GM 编号从 0 开始）
    private static final int VIOLIN = 40;
    private static final int CELLO = 42;
    private static final int FLUTE = 73;

    /** 旋律通常在 G3~C7 之间（55~96），超出这个范围的高音更可能是装饰音或泛音。 */
    private static final int MELODY_LOW = 55;
    private static final int MELODY_HIGH = 96;

    private Melody() {
    }

    /** 抽主旋律；抽不出来就原样返回。 */
    static Score extract(Score score) {
        double secondsPerTick = secondsPerTick(score);
        long minLength = Math.max(1, Math.round(MIN_LENGTH_SECONDS / Math.max(secondsPerTick, 1e-9)));
        long tolerance = Math.max(1, Math.round(TOLERANCE_SECONDS / Math.max(secondsPerTick, 1e-9)));

        List<Score.Note> candidates = new ArrayList<>();
        for (Score.Part part : score.parts) {
            if (part.isDrum) {
                continue;
            }
            for (Score.Note note : part.notes) {
                if (note.duration() >= minLength) {
                    candidates.add(note);
                }
            }
        }
        if (candidates.isEmpty()) {
            return score;
        }
        // 起点靠前的优先；同起点取更高的音
        candidates.sort(Comparator.comparingLong(Score.Note::start)
                .thenComparing(Comparator.comparingInt(Score.Note::pitch).reversed()));

        long window = Math.max(1, Math.round(ONSET_WINDOW_SECONDS / Math.max(secondsPerTick, 1e-9)));

        // 第一遍：同一个 60ms 窗口里只保留最高的音
        List<Score.Note> pick = new ArrayList<>();
        long windowEnd = -1;
        int windowBest = -1;
        for (Score.Note note : candidates) {
            if (note.start() >= windowEnd) {
                if (windowBest >= 0) {
                    pick.add(candidates.get(windowBest));
                }
                windowEnd = note.start() + window;
                windowBest = candidates.indexOf(note);
            } else if (windowBest >= 0) {
                Score.Note best = candidates.get(windowBest);
                boolean noteInRange = note.pitch() >= MELODY_LOW && note.pitch() <= MELODY_HIGH;
                boolean bestInRange = best.pitch() >= MELODY_LOW && best.pitch() <= MELODY_HIGH;
                boolean better;
                if (noteInRange != bestInRange) {
                    better = noteInRange;
                } else {
                    better = note.pitch() > best.pitch();
                }
                if (better) {
                    windowBest = candidates.indexOf(note);
                }
            }
        }
        if (windowBest >= 0) {
            pick.add(candidates.get(windowBest));
        }
        pick.sort(Comparator.comparingLong(Score.Note::start));

        // 第二遍：按时间铺开，重叠的丢掉
        List<Score.Note> melody = new ArrayList<>();
        long lastEnd = -1;
        for (Score.Note note : pick) {
            if (note.start() + tolerance < lastEnd) {
                continue;
            }
            melody.add(note);
            lastEnd = Math.max(lastEnd, note.start() + note.duration());
        }

        // 第三遍：剔掉比中位音高低一个八度以上的音（那些通常是贝斯的残留）
        if (melody.size() > 8) {
            List<Integer> pitches = new ArrayList<>();
            for (Score.Note note : melody) {
                pitches.add(note.pitch());
            }
            pitches.sort(Comparator.naturalOrder());
            int median = pitches.get(pitches.size() / 2) - 6;
            List<Score.Note> filtered = new ArrayList<>();
            for (Score.Note note : melody) {
                if (note.pitch() >= median - 14) {
                    filtered.add(note);
                }
            }
            if (filtered.size() >= 4) {
                melody = filtered;
            }
        }
        if (melody.isEmpty()) {
            return score;
        }
        // 合并"同一个音被切成几段"的情况，避免谱面上一堆碎音
        List<Score.Note> mergedNotes = new ArrayList<>();
        for (Score.Note note : melody) {
            Score.Note previous = mergedNotes.isEmpty() ? null : mergedNotes.get(mergedNotes.size() - 1);
            if (previous != null && previous.pitch() == note.pitch()
                    && note.start() <= previous.start() + previous.duration() + tolerance * 2) {
                long end = Math.max(previous.start() + previous.duration(),
                        note.start() + note.duration());
                mergedNotes.set(mergedNotes.size() - 1,
                        new Score.Note(previous.pitch(), previous.start(), end - previous.start(),
                                Math.max(previous.velocity(), note.velocity())));
            } else {
                mergedNotes.add(note);
            }
        }
        melody = mergedNotes;
        if (melody.isEmpty()) {
            return score;
        }
        // 补缝：相邻两音间隙很小时，把前一个音延到下一个音开始，听感上不会"断"
        long fillLimit = Math.max(1, Math.round(FILL_GAP_SECONDS / Math.max(secondsPerTick, 1e-9)));
        for (int index = 0; index < melody.size() - 1; index++) {
            Score.Note current = melody.get(index);
            Score.Note next = melody.get(index + 1);
            long currentEnd = current.start() + current.duration();
            long gap = next.start() - currentEnd;
            if (gap > 0 && gap <= fillLimit) {
                melody.set(index, new Score.Note(current.pitch(), current.start(),
                        next.start() - current.start(), current.velocity()));
            }
        }

        Score result = new Score();
        result.resolution = score.resolution;
        result.bpm = score.bpm;
        Score.Part part = new Score.Part("主旋律", guessProgram(melody));
        part.notes.addAll(melody);
        result.parts.add(part);
        result.sortNotes();
        return result;
    }

    private static double secondsPerTick(Score score) {
        int resolution = score.resolution > 0 ? score.resolution : 480;
        double bpm = score.bpm > 0 ? score.bpm : 120;
        return 60.0 / (bpm * resolution);
    }

    /** 按音域猜个不难听的音色：高音区长笛，中音区小提琴，低音区大提琴。 */
    private static int guessProgram(List<Score.Note> notes) {
        int total = 0;
        for (Score.Note note : notes) {
            total += note.pitch();
        }
        double average = total / (double) notes.size();
        if (average >= 72) {
            return FLUTE;
        }
        if (average >= 57) {
            return VIOLIN;
        }
        return CELLO;
    }
}
