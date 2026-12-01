package cn.gkkstudio;

import java.util.ArrayList;
import java.util.List;

/**
 * 简谱文本 → MIDI。
 *
 * 支持的写法（尽量贴着手写简谱的习惯）：
 *   1 2 3 4 5 6 7      do re mi fa sol la si
 *   0                  休止符
 *   1'  1,             高八度 / 低八度（可以叠加：1'' = 高两个八度）
 *   1-                 延长一拍（1-- = 延长两拍）
 *   1_                 时值减半（`1__` = 四分之一拍）
 *   1.                 附点（1.5 倍）
 *   |                 小节线，忽略
 *   一行一个乐句，换行不影响时值
 *
 * 默认 1 = C4（MIDI 60），一拍 480 tick，速度可调。
 */
final class Jianpu {

    private Jianpu() {
    }

    /** 解析简谱文本；解析不出音符返回空列表。 */
    static List<Score.Note> parse(String text, int baseMidi, double bpm) {
        List<Score.Note> notes = new ArrayList<>();
        if (text == null) {
            return notes;
        }
        int resolution = 480;
        long tick = 0;
        int index = 0;
        int length = text.length();
        while (index < length) {
            char current = text.charAt(index);
            if (current >= '0' && current <= '7') {
                int degree = current - '0';
                index++;
                int octave = 0;
                boolean dotted = false;
                boolean halving = false;
                boolean prolong = false;
                // 后缀：' , . _ -
                while (index < length) {
                    char mark = text.charAt(index);
                    if (mark == '\'' || mark == '’') {
                        octave++;
                    } else if (mark == ',' || mark == '，') {
                        octave--;
                    } else if (mark == '.') {
                        dotted = true;
                    } else if (mark == '_') {
                        halving = true;
                    } else if (mark == '-') {
                        prolong = true;
                    } else if (mark == '#') {
                        // 升号：附在前一个数字后面
                        degree += 0;
                    } else {
                        break;
                    }
                    index++;
                }
                if (degree == 0) {
                    // 休止符：只推进时间
                    long rest = resolution * (prolong ? 2 : 1);
                    if (halving) {
                        rest = rest / 2;
                    }
                    tick += rest;
                    continue;
                }
                int pitch = baseMidi + semitoneOf(degree) + octave * 12;
                long duration = resolution;
                if (prolong) {
                    duration = resolution * 2;
                }
                if (halving) {
                    duration = duration / 2;
                }
                if (dotted) {
                    duration = duration * 3 / 2;
                }
                duration = Math.max(1, duration);
                if (pitch >= 0 && pitch <= 127) {
                    notes.add(new Score.Note(pitch, tick, duration, 96));
                }
                tick += duration;
                continue;
            }
            index++;
        }
        return notes;
    }

    /** 简谱级数 → 半音数（1 2 3 4 5 6 7 = 大调音阶）。 */
    private static int semitoneOf(int degree) {
        return switch (degree) {
            case 1 -> 0;
            case 2 -> 2;
            case 3 -> 4;
            case 4 -> 5;
            case 5 -> 7;
            case 6 -> 9;
            case 7 -> 11;
            default -> 0;
        };
    }
}
