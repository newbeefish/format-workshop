package cn.gkkstudio;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 把 {@link Score} 写成各种“音符描述格式”。
 *
 * <p>MIDI 之外全部是纯文本 / XML，自己写，不依赖任何库：
 * MusicXML（MuseScore 等能开）、ABC 记谱、LilyPond、简谱文本。
 */
final class ScoreExport {

    private static final String[] STEP = {"C", "C", "D", "D", "E", "F", "F", "G", "G", "A", "A", "B"};
    private static final int[] ALTER = {0, 1, 0, 1, 0, 0, 1, 0, 1, 0, 1, 0};

    private ScoreExport() {
    }

    /** 按扩展名挑格式。 */
    static void write(Score score, Path target, String title) throws Exception {
        String name = target.getFileName().toString().toLowerCase(Locale.ROOT);
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (name.endsWith(".mid") || name.endsWith(".midi")) {
            score.save(target);
        } else if (name.endsWith(".musicxml") || name.endsWith(".xml")) {
            Files.writeString(target, musicXml(score, title), StandardCharsets.UTF_8);
        } else if (name.endsWith(".abc")) {
            Files.writeString(target, abc(score, title), StandardCharsets.UTF_8);
        } else if (name.endsWith(".ly")) {
            Files.writeString(target, lilyPond(score, title), StandardCharsets.UTF_8);
        } else if (name.endsWith(".txt") || name.endsWith(".jianpu")) {
            Files.writeString(target, jianpu(score, title), StandardCharsets.UTF_8);
        } else {
            throw new IllegalArgumentException("不支持的谱面格式：" + name);
        }
    }

    // ------------------------------------------------------------------ 公共

    /** 同一个起始时刻的音符合成一个“和弦事件”。 */
    private record Chord(long start, long duration, List<Score.Note> notes) {
    }

    private static List<Chord> chords(Score.Part part) {
        Map<Long, List<Score.Note>> byStart = new LinkedHashMap<>();
        for (Score.Note note : part.notes) {
            byStart.computeIfAbsent(note.start(), unused -> new ArrayList<>()).add(note);
        }
        List<Chord> chords = new ArrayList<>();
        for (Map.Entry<Long, List<Score.Note>> entry : byStart.entrySet()) {
            List<Score.Note> group = entry.getValue();
            long duration = 1;
            for (Score.Note note : group) {
                duration = Math.max(duration, note.duration());
            }
            chords.add(new Chord(entry.getKey(), duration, group));
        }
        chords.sort(Comparator.comparingLong(Chord::start));
        return chords;
    }

    /** 把和弦事件按“不重叠”拆成多个声部（同一时刻只能有一个事件）。 */
    private static List<List<Chord>> voices(List<Chord> chords) {
        List<List<Chord>> voices = new ArrayList<>();
        for (Chord chord : chords) {
            boolean placed = false;
            for (List<Chord> voice : voices) {
                Chord last = voice.isEmpty() ? null : voice.get(voice.size() - 1);
                if (last == null || last.start() + last.duration() <= chord.start()) {
                    voice.add(chord);
                    placed = true;
                    break;
                }
            }
            if (!placed) {
                List<Chord> voice = new ArrayList<>();
                voice.add(chord);
                voices.add(voice);
            }
        }
        return voices;
    }

    private static int barTicks(Score score) {
        return Math.max(1, score.resolution * score.beatsPerBar * 4 / Math.max(1, score.beatUnit));
    }

    private static String stepOf(int pitch) {
        return STEP[pitch % 12];
    }

    private static int alterOf(int pitch) {
        return ALTER[pitch % 12];
    }

    private static int octaveOf(int pitch) {
        return pitch / 12 - 1;
    }

    // ------------------------------------------------------------------ MusicXML

    static String musicXml(Score score, String title) {
        int divisions = Math.max(1, score.resolution);
        int bar = barTicks(score);
        StringBuilder out = new StringBuilder();
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");

        out.append("<score-partwise version=\"4.0\">\n");
        out.append("  <work><work-title>").append(escape(title)).append("</work-title></work>\n");
        out.append("  <identification><encoding><software>格式作坊</software></encoding></identification>\n");
        out.append("  <part-list>\n");
        List<Score.Part> parts = score.nonEmpty();
        for (int index = 0; index < parts.size(); index++) {
            out.append("    <score-part id=\"P").append(index + 1).append("\">")
                    .append("<part-name>").append(escape(parts.get(index).name)).append("</part-name>")
                    .append("</score-part>\n");
        }
        out.append("  </part-list>\n");
        long end = Math.max(bar, score.endTick());
        int measures = (int) Math.ceil(end / (double) bar);
        for (int index = 0; index < parts.size(); index++) {
            Score.Part part = parts.get(index);
            out.append("  <part id=\"P").append(index + 1).append("\">\n");
            List<List<Chord>> voices = voices(chords(part));
            for (int measure = 0; measure < measures; measure++) {
                long from = (long) measure * bar;
                long to = from + bar;
                out.append("    <measure number=\"").append(measure + 1).append("\">\n");
                if (measure == 0) {
                    out.append("      <attributes><divisions>").append(divisions).append("</divisions>")
                            .append("<key><fifths>0</fifths></key>")
                            .append("<time><beats>").append(score.beatsPerBar).append("</beats>")
                            .append("<beat-type>").append(score.beatUnit).append("</beat-type></time>");
                    int middle = (part.lowest() + part.highest()) / 2;
                    if (middle < 52) {
                        out.append("<clef><sign>F</sign><line>4</line></clef>");
                    } else if (middle < 57) {
                        out.append("<clef><sign>C</sign><line>3</line></clef>");
                    } else {
                        out.append("<clef><sign>G</sign><line>2</line></clef>");
                    }
                    out.append("</attributes>\n")
                            .append("      <direction placement=\"above\"><direction-type><metronome>")
                            .append("<beat-unit>quarter</beat-unit><per-minute>")
                            .append(Math.round(score.bpm)).append("</per-minute></metronome></direction-type>")
                            .append("<sound tempo=\"").append(String.format(Locale.ROOT, "%.1f", score.bpm))
                            .append("\"/></direction>\n");
                }
                for (int voiceIndex = 0; voiceIndex < voices.size(); voiceIndex++) {
                    long cursor = from;
                    int voiceNumber = voiceIndex + 1;
                    for (Chord chord : voices.get(voiceIndex)) {
                        if (chord.start() < from) {
                            continue;
                        }
                        if (chord.start() >= to) {
                            break;
                        }
                        long start = Math.max(chord.start(), from);
                        if (start > cursor) {
                            out.append("      <forward><duration>").append(start - cursor)
                                    .append("</duration><voice>").append(voiceNumber).append("</voice></forward>\n");
                            cursor = start;
                        }
                        long duration = Math.min(chord.duration(), to - start);
                        boolean first = true;
                        for (Score.Note note : chord.notes()) {
                            out.append("      <note>");
                            if (!first) {
                                out.append("<chord/>");
                            }
                            out.append("<pitch><step>").append(stepOf(note.pitch())).append("</step>");
                            int alter = alterOf(note.pitch());
                            if (alter != 0) {
                                out.append("<alter>").append(alter).append("</alter>");
                            }
                            out.append("<octave>").append(octaveOf(note.pitch())).append("</octave></pitch>")
                                    .append("<duration>").append(duration).append("</duration>")
                                    .append("<voice>").append(voiceNumber).append("</voice>")
                                    .append("<type>").append(typeOf(duration, score.resolution)).append("</type>")
                                    .append("</note>\n");
                            first = false;
                        }
                        cursor = start + duration;
                    }
                    if (cursor < to) {
                        out.append("      <forward><duration>").append(to - cursor)
                                .append("</duration><voice>").append(voiceNumber).append("</voice></forward>\n");
                    }
                    if (voiceIndex + 1 < voices.size()) {
                        out.append("      <backup><duration>").append(bar).append("</duration></backup>\n");
                    }
                }
                out.append("    </measure>\n");
            }
            out.append("  </part>\n");
        }
        out.append("</score-partwise>\n");
        return out.toString();
    }

    private static String typeOf(long duration, int resolution) {
        long[] values = {4 * resolution, 2 * resolution, resolution, resolution / 2,
                resolution / 4, resolution / 8, resolution / 16};
        String[] names = {"whole", "half", "quarter", "eighth", "16th", "32nd", "64th"};
        for (int index = 0; index < values.length; index++) {
            if (values[index] > 0 && duration == values[index]) {
                return names[index];
            }
        }
        return "quarter";
    }

    // ------------------------------------------------------------------ ABC

    static String abc(Score score, String title) {
        StringBuilder out = new StringBuilder();
        out.append("X:1\n");
        out.append("T:").append(title.replace('\n', ' ')).append("\n");
        out.append("M:").append(score.beatsPerBar).append("/").append(score.beatUnit).append("\n");
        out.append("L:1/16\n");
        out.append("Q:1/4=").append(Math.round(score.bpm)).append("\n");
        out.append("K:C\n");
        List<Score.Part> parts = score.nonEmpty();
        for (int index = 0; index < parts.size(); index++) {
            Score.Part part = parts.get(index);
            out.append("V:").append(index + 1).append(" name=\"").append(part.name)
                    .append("\" program=\"").append(part.program + 1).append("\" clef=treble\n");
        }
        int bar = barTicks(score);
        int sixteenth = Math.max(1, score.resolution / 4);
        for (int index = 0; index < parts.size(); index++) {
            Score.Part part = parts.get(index);
            out.append("[V:").append(index + 1).append("] ");
            long cursor = 0;
            int notesInBar = 0;
            for (Chord chord : chords(part)) {
                if (chord.start() > cursor) {
                    out.append(rest((chord.start() - cursor) / sixteenth)).append(' ');
                    cursor = chord.start();
                }
                long ticks = Math.max(1, chord.duration() / sixteenth);
                if (chord.notes().size() == 1) {
                    out.append(abcNote(chord.notes().get(0).pitch()));
                } else {
                    out.append('[');
                    for (Score.Note note : chord.notes()) {
                        out.append(abcNote(note.pitch())).append(' ');
                    }
                    out.setLength(out.length() - 1);
                    out.append(']');
                }
                out.append(abcLength(ticks)).append(' ');
                cursor = chord.start() + chord.duration();
                notesInBar += (int) ticks;
                if (notesInBar >= 16) {
                    out.append("| ");
                    notesInBar = 0;
                }
            }
            out.append("]\n");
        }
        return out.toString();
    }

    private static String abcNote(int pitch) {
        String step = stepOf(pitch).toLowerCase(Locale.ROOT);
        int octave = octaveOf(pitch);
        StringBuilder out = new StringBuilder();
        int alter = alterOf(pitch);
        if (alter > 0) {
            out.append('^');
        } else if (alter < 0) {
            out.append('_');
        }
        if (octave >= 5) {
            out.append(step);
            out.append("'".repeat(octave - 5));
        } else if (octave == 4) {
            out.append(step.toUpperCase(Locale.ROOT));
        } else {
            out.append(step.toUpperCase(Locale.ROOT));
            out.append(",".repeat(4 - octave));
        }
        return out.toString();
    }

    private static String abcLength(long sixteenths) {
        if (sixteenths <= 1) {
            return "";
        }
        if (sixteenths % 2 == 0) {
            return String.valueOf(sixteenths);
        }
        return sixteenths + "/2";
    }

    private static String rest(long sixteenths) {
        return "z" + (sixteenths <= 1 ? "" : abcLength(sixteenths));
    }

    // ------------------------------------------------------------------ LilyPond

    static String lilyPond(Score score, String title) {
        StringBuilder out = new StringBuilder();
        out.append("\\version \"2.24.0\"\n\n");
        out.append("\\header { title = \"").append(title.replace("\"", "'")).append("\" }\n\n");
        out.append("\\score {\n  \\new StaffGroup <<\n");
        for (Score.Part part : score.nonEmpty()) {
            out.append("    \\new Staff {\n");
            out.append("      \\set Staff.instrumentName = \"").append(part.name.replace("\"", "'")).append("\"\n");
            out.append("      \\set Staff.midiInstrument = \"").append(midiNameOf(part.program)).append("\"\n");
            int middle = (part.lowest() + part.highest()) / 2;
            out.append("      \\clef ").append(middle < 52 ? "bass" : middle < 57 ? "alto" : "treble").append('\n');
            out.append("      \\tempo 4 = ").append(Math.round(score.bpm)).append('\n');
            List<List<Chord>> voices = voices(chords(part));
            if (voices.size() == 1) {
                out.append("      ").append(lilyVoice(voices.get(0), score)).append('\n');
            } else {
                out.append("      << ");
                for (int index = 0; index < voices.size(); index++) {
                    out.append("{ ").append(lilyVoice(voices.get(index), score)).append(" } ");
                    if (index + 1 < voices.size()) {
                        out.append("\\\\ ");
                    }
                }
                out.append(">>\n");
            }
            out.append("    }\n");
        }
        out.append("  >>\n  \\layout { }\n  \\midi { }\n}\n");
        return out.toString();
    }

    private static String lilyVoice(List<Chord> chords, Score score) {
        StringBuilder out = new StringBuilder();
        int bar = barTicks(score);
        long cursor = 0;
        for (Chord chord : chords) {
            if (chord.start() > cursor) {
                out.append('r').append(lilyLength(chord.start() - cursor, score.resolution)).append(' ');
            }
            if (chord.notes().size() == 1) {
                out.append(lilyPitch(chord.notes().get(0).pitch()))
                        .append(lilyLength(chord.duration(), score.resolution)).append(' ');
            } else {
                out.append('<');
                for (Score.Note note : chord.notes()) {
                    out.append(lilyPitch(note.pitch())).append(' ');
                }
                out.setLength(out.length() - 1);
                out.append('>').append(lilyLength(chord.duration(), score.resolution)).append(' ');
            }
            cursor = chord.start() + chord.duration();
            if (cursor % bar == 0) {
                out.append("| ");
            }
        }
        return out.toString().trim();
    }

    private static String lilyPitch(int pitch) {
        String step = stepOf(pitch).toLowerCase(Locale.ROOT);
        int octave = octaveOf(pitch) - 4;
        StringBuilder out = new StringBuilder(step);
        if (alterOf(pitch) > 0) {
            out.append("is");
        }
        if (octave > 0) {
            out.append("'".repeat(octave));
        } else if (octave < 0) {
            out.append(",".repeat(-octave));
        }
        return out.toString();
    }

    private static String lilyLength(long ticks, int resolution) {
        long quarter = Math.max(1, resolution);
        if (ticks % (quarter * 4) == 0) {
            return "1";
        }
        if (ticks % (quarter * 2) == 0) {
            return "2";
        }
        if (ticks % quarter == 0) {
            return "4";
        }
        if (ticks % (quarter / 2) == 0) {
            return "8";
        }
        if (ticks % (quarter / 4) == 0) {
            return "16";
        }
        return "16";
    }

    private static String midiNameOf(int program) {
        return InstrumentTable.midiName(program);
    }

    // ------------------------------------------------------------------ 简谱

    static String jianpu(Score score, String title) {
        StringBuilder out = new StringBuilder();
        out.append(title).append('\n');
        out.append("1=C  ").append(score.beatsPerBar).append('/').append(score.beatUnit)
                .append("  ♩=").append(Math.round(score.bpm))
                .append("   共 ").append(score.nonEmpty().size()).append(" 个声部，")
                .append(score.noteCount()).append(" 个音\n");
        out.append("说明：数字 1-7 是音级，' 升八度，, 降八度，- 延长一拍，下划线 _ 减半（__ 再减半），0 是休止符\n");
        out.append("=".repeat(72)).append("\n\n");
        int bar = barTicks(score);
        for (Score.Part part : score.nonEmpty()) {
            out.append("【").append(part.name).append("】 GM ").append(part.program + 1)
                    .append(" ").append(InstrumentTable.displayName(part.program)).append('\n');
            StringBuilder line = new StringBuilder();
            int beatsInBar = 0;
            for (Chord chord : chords(part)) {
                if (beatsInBar >= score.beatsPerBar) {
                    line.append("| ");
                    beatsInBar = 0;
                }
                long beats = Math.max(1, Math.round(chord.duration() / (double) score.resolution));
                String token = jianpuToken(chord.notes());
                line.append(token);
                for (int extra = 1; extra < beats; extra++) {
                    line.append(" -");
                }
                line.append(' ');
                beatsInBar += (int) beats;
            }
            out.append(wrap(line.toString().trim(), 72)).append('\n');
            out.append("下限 MIDI ").append(part.lowest()).append("（").append(InstrumentTable.noteName(part.lowest()))
                    .append("），上限 MIDI ").append(part.highest()).append("（")
                    .append(InstrumentTable.noteName(part.highest())).append("）\n\n");
        }
        return out.toString();
    }

    private static String jianpuToken(List<Score.Note> notes) {
        if (notes.isEmpty()) {
            return "0";
        }
        StringBuilder out = new StringBuilder();
        for (Score.Note note : notes) {
            int semitone = note.pitch() % 12;
            int[] degrees = {1, 1, 2, 2, 3, 4, 4, 5, 5, 6, 6, 7};
            int degree = degrees[semitone];
            if (alterOf(note.pitch()) > 0) {
                out.append('#');
            }
            out.append(degree);
            int octave = octaveOf(note.pitch()) - 4;
            if (octave > 0) {
                out.append("'".repeat(octave));
            } else if (octave < 0) {
                out.append(",".repeat(-octave));
            }
            out.append(' ');
        }
        return out.toString().trim();
    }

    private static String wrap(String text, int width) {
        StringBuilder out = new StringBuilder();
        int line = 0;
        for (String token : text.split(" ")) {
            if (line + token.length() + 1 > width) {
                out.append('\n');
                line = 0;
            }
            out.append(token).append(' ');
            line += token.length() + 1;
        }
        return out.toString().trim();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
