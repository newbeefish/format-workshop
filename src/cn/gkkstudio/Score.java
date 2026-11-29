package cn.gkkstudio;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sound.midi.MetaMessage;
import javax.sound.midi.MidiEvent;
import javax.sound.midi.MidiMessage;
import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.ShortMessage;
import javax.sound.midi.Track;

/**
 * 一份“谱子”的中立表示：若干条乐器轨，每条轨里是音符。
 *
 * <p>引擎统一吐 MIDI，这里读进来，再导出成 MIDI / MusicXML / ABC / LilyPond / 简谱。
 */
final class Score {

    /** 一个音：MIDI 音高、起始 tick、时值 tick、力度。 */
    record Note(int pitch, long start, long duration, int velocity) {

        long end() {
            return this.start + Math.max(1, this.duration);
        }
    }

    /** 一条轨：乐器名 + GM 音色号 + 音符。 */
    static final class Part {

        final String name;
        int program;
        boolean isDrum;
        final List<Note> notes = new ArrayList<>();

        Part(String name, int program) {
            this.name = name;
            this.program = program;
        }

        boolean isEmpty() {
            return this.notes.isEmpty();
        }

        long end() {
            long end = 0;
            for (Note note : this.notes) {
                end = Math.max(end, note.end());
            }
            return end;
        }

        int lowest() {
            int low = 127;
            for (Note note : this.notes) {
                low = Math.min(low, note.pitch());
            }
            return low;
        }

        int highest() {
            int high = 0;
            for (Note note : this.notes) {
                high = Math.max(high, note.pitch());
            }
            return high;
        }
    }

    int resolution = 480;
    double bpm = 120.0;
    int beatsPerBar = 4;
    int beatUnit = 4;
    final List<Part> parts = new ArrayList<>();

    long endTick() {
        long end = 0;
        for (Part part : this.parts) {
            end = Math.max(end, part.end());
        }
        return end;
    }

    double seconds() {
        return endTick() / (double) this.resolution * (60.0 / this.bpm);
    }

    int noteCount() {
        int count = 0;
        for (Part part : this.parts) {
            count += part.notes.size();
        }
        return count;
    }

    List<Part> nonEmpty() {
        List<Part> result = new ArrayList<>();
        for (Part part : this.parts) {
            if (!part.isEmpty()) {
                result.add(part);
            }
        }
        return result;
    }

    void sortNotes() {
        for (Part part : this.parts) {
            part.notes.sort(Comparator.comparingLong(Note::start).thenComparingInt(Note::pitch));
        }
    }

    /** 把所有轨合并成一条（“混合 / 总乐器”视图）。 */
    Part merged(String name, int program) {
        Part part = new Part(name, program);
        for (Part source : this.parts) {
            part.notes.addAll(source.notes);
        }
        part.notes.sort(Comparator.comparingLong(Note::start).thenComparingInt(Note::pitch));
        return part;
    }

    // ------------------------------------------------------------------ 读

    static Score load(Path midi) throws Exception {
        Sequence sequence = MidiSystem.getSequence(midi.toFile());
        Score score = new Score();
        score.resolution = Math.max(1, sequence.getResolution());
        int index = 0;
        for (Track track : sequence.getTracks()) {
            index++;
            readTrack(track, score, index);
        }
        score.sortNotes();
        List<Part> kept = score.nonEmpty();
        if (kept.isEmpty()) {
            throw new IllegalStateException("MIDI 里没有音符");
        }
        score.parts.clear();
        score.parts.addAll(kept);
        return score;
    }

    private static void readTrack(Track track, Score score, int trackIndex) {
        String name = "";
        int program = 0;
        boolean sawProgram = false;
        Map<Integer, List<long[]>> open = new HashMap<>();
        List<Note> notes = new ArrayList<>();
        for (int index = 0; index < track.size(); index++) {
            MidiEvent event = track.get(index);
            MidiMessage message = event.getMessage();
            long tick = event.getTick();
            if (message instanceof MetaMessage meta) {
                if (meta.getType() == 0x03) {
                    String text = new String(meta.getData(), StandardCharsets.UTF_8).trim();
                    if (!text.isEmpty()) {
                        name = text;
                    }
                } else if (meta.getType() == 0x51 && score.bpm == 120.0) {
                    byte[] data = meta.getData();
                    if (data.length >= 3) {
                        int micros = ((data[0] & 0xFF) << 16) | ((data[1] & 0xFF) << 8) | (data[2] & 0xFF);
                        if (micros > 0) {
                            score.bpm = 60_000_000.0 / micros;
                        }
                    }
                } else if (meta.getType() == 0x58) {
                    byte[] data = meta.getData();
                    if (data.length >= 2) {
                        score.beatsPerBar = Math.max(1, data[0] & 0xFF);
                        score.beatUnit = Math.max(1, 1 << (data[1] & 0xFF));
                    }
                }
                continue;
            }
            if (!(message instanceof ShortMessage shortMessage)) {
                continue;
            }
            int command = shortMessage.getCommand();
            int channel = shortMessage.getChannel();
            if (command == ShortMessage.PROGRAM_CHANGE) {
                if (!sawProgram) {
                    program = shortMessage.getData1();
                    sawProgram = true;
                }
            } else if (command == ShortMessage.NOTE_ON) {
                int pitch = shortMessage.getData1();
                int velocity = shortMessage.getData2();
                int key = channel * 128 + pitch;
                if (velocity > 0) {
                    open.computeIfAbsent(key, unused -> new ArrayList<>())
                            .add(new long[]{tick, velocity});
                } else {
                    closeNote(open, key, tick, notes);
                }
            } else if (command == ShortMessage.NOTE_OFF) {
                closeNote(open, channel * 128 + shortMessage.getData1(), tick, notes);
            }
        }
        if (notes.isEmpty()) {
            return;
        }
        String label = name.isEmpty() ? "轨道 " + trackIndex : name;
        Part part = new Part(label, program);
        part.notes.addAll(notes);
        score.parts.add(part);
    }

    private static void closeNote(Map<Integer, List<long[]>> open, int key, long tick, List<Note> notes) {
        List<long[]> stack = open.get(key);
        if (stack == null || stack.isEmpty()) {
            return;
        }
        long[] start = stack.remove(stack.size() - 1);
        int pitch = key % 128;
        notes.add(new Note(pitch, start[0], Math.max(1, tick - start[0]), (int) start[1]));
    }

    // ------------------------------------------------------------------ 写

    /** 写标准 MIDI Type 1：一条轨一个乐器，各自占一个通道。 */
    void save(Path target) throws Exception {
        Sequence sequence = new Sequence(Sequence.PPQ, this.resolution);
        boolean first = true;
        int index = 0;
        for (Part part : this.nonEmpty()) {
            Track track = sequence.createTrack();
            track.add(new MidiEvent(meta(0x03, part.name.getBytes(StandardCharsets.UTF_8)), 0));
            if (first) {
                track.add(new MidiEvent(metaTempo(this.bpm), 0));
                track.add(new MidiEvent(metaTimeSignature(this.beatsPerBar, this.beatUnit), 0));
                first = false;
            }
            int channel = part.isDrum ? 9 : index % 16;
            int program = part.program > 127 ? InstrumentTable.familyAnchor(part.program) : part.program;
            track.add(new MidiEvent(programChange(channel, program), 0));
            for (Note note : part.notes) {
                track.add(new MidiEvent(noteOn(channel, note.pitch(), Math.max(1, note.velocity())), note.start()));
                track.add(new MidiEvent(noteOff(channel, note.pitch()), note.end()));
            }
            index++;
        }
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        MidiSystem.write(sequence, 1, target.toFile());
    }

    private static MidiMessage noteOn(int channel, int pitch, int velocity) throws Exception {
        return new ShortMessage(ShortMessage.NOTE_ON, channel, pitch, velocity);
    }

    private static MidiMessage noteOff(int channel, int pitch) throws Exception {
        return new ShortMessage(ShortMessage.NOTE_OFF, channel, pitch, 0);
    }

    private static MidiMessage programChange(int channel, int program) throws Exception {
        return new ShortMessage(ShortMessage.PROGRAM_CHANGE, channel, Math.max(0, Math.min(127, program)), 0);
    }

    private static MetaMessage meta(int type, byte[] data) throws Exception {
        MetaMessage message = new MetaMessage();
        message.setMessage(type, data, data.length);
        return message;
    }

    private static MetaMessage metaTempo(double bpm) throws Exception {
        int micros = (int) Math.round(60_000_000.0 / Math.max(20.0, bpm));
        return meta(0x51, new byte[]{(byte) ((micros >> 16) & 0xFF),
                (byte) ((micros >> 8) & 0xFF), (byte) (micros & 0xFF)});
    }

    private static MetaMessage metaTimeSignature(int beats, int unit) throws Exception {
        int power = 0;
        int value = Math.max(1, unit);
        while (value > 1 && power < 8) {
            value /= 2;
            power++;
        }
        return meta(0x58, new byte[]{(byte) beats, (byte) power, 24, 8});
    }
}
