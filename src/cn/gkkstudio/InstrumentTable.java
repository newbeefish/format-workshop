package cn.gkkstudio;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 乐器参考表：GM 128 音色 + 常见民族乐器。
 *
 * <p>数据来源：General MIDI Level 1 Sound Set 规范（音色名与编号）+ 常规管弦乐 / 民族乐器
 * 音域表（音域按“实际发声音高”记，用 MIDI 音高表示，A4 = 69 = 440 Hz）。
 * 扒谱时用它做三件事：给轨道标名字、给 LilyPond 填 midiInstrument、
 * 超过 16 轨时把乐器合并到同家族里最接近的音色。
 */
final class InstrumentTable {

    /** 一件乐器：GM 编号、中文名、英文名（LilyPond 用）、音域下限、音域上限、家族。 */
    record Info(int program, String chinese, String english, int low, int high, String family) {

        double lowHz() {
            return hz(this.low);
        }

        double highHz() {
            return hz(this.high);
        }
    }

    private static final List<Info> TABLE = new ArrayList<>();
    private static final String[] NOTE_NAMES = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};

    static {
        String data = """
                0;大钢琴;acoustic grand;21;108;钢琴
                1;明亮钢琴;bright acoustic;21;108;钢琴
                2;电钢;electric grand;21;108;钢琴
                3;酒吧钢琴;honky-tonk;21;108;钢琴
                4;电钢琴 1;electric piano 1;28;103;钢琴
                5;电钢琴 2;electric piano 2;28;103;钢琴
                6;大键琴;harpsichord;29;89;钢琴
                7;击弦古钢琴;clavinet;36;96;钢琴
                8;钢片琴;celesta;60;108;键盘
                9;钟琴;glockenspiel;79;108;键盘
                10;八音盒;music box;60;108;键盘
                11;颤音琴;vibraphone;53;89;键盘
                12;马林巴;marimba;45;96;键盘
                13;木琴;xylophone;65;108;键盘
                14;管钟;tubular bells;60;84;键盘
                15;洋琴;dulcimer;48;84;键盘
                16;拉杆风琴;drawbar organ;36;96;风琴
                17;打击风琴;percussive organ;36;96;风琴
                18;摇滚风琴;rock organ;36;96;风琴
                19;教堂管风琴;church organ;36;96;风琴
                20;簧风琴;reed organ;36;96;风琴
                21;手风琴;accordion;53;96;风琴
                22;口琴;harmonica;60;96;风琴
                23;探戈手风琴;tango accordion;53;96;风琴
                24;尼龙吉他;acoustic guitar (nylon);40;88;吉他
                25;钢弦吉他;acoustic guitar (steel);40;88;吉他
                26;爵士吉他;electric guitar (jazz);40;88;吉他
                27;清音电吉他;electric guitar (clean);40;88;吉他
                28;闷音电吉他;electric guitar (muted);40;88;吉他
                29;过载吉他;overdriven guitar;40;88;吉他
                30;失真吉他;distortion guitar;40;88;吉他
                31;吉他泛音;guitar harmonics;40;88;吉他
                32;原声贝斯;acoustic bass;28;67;贝斯
                33;指弹电贝斯;electric bass (finger);28;67;贝斯
                34;拨片电贝斯;electric bass (pick);28;67;贝斯
                35;无品贝斯;fretless bass;28;67;贝斯
                36;击弦贝斯 1;slap bass 1;28;67;贝斯
                37;击弦贝斯 2;slap bass 2;28;67;贝斯
                38;合成贝斯 1;synth bass 1;24;72;贝斯
                39;合成贝斯 2;synth bass 2;24;72;贝斯
                40;小提琴;violin;55;103;弦乐
                41;中提琴;viola;48;91;弦乐
                42;大提琴;cello;36;76;弦乐
                43;低音提琴;contrabass;28;67;弦乐
                44;震音弦乐;tremolo strings;28;103;弦乐
                45;拨弦弦乐;pizzicato strings;28;103;弦乐
                46;竖琴;orchestral harp;23;104;弦乐
                47;定音鼓;timpani;41;60;打击
                48;弦乐合奏 1;string ensemble 1;28;108;弦乐
                49;弦乐合奏 2;string ensemble 2;28;108;弦乐
                50;合成弦乐 1;synth strings 1;28;108;弦乐
                51;合成弦乐 2;synth strings 2;28;108;弦乐
                52;人声“啊”;choir aahs;48;84;人声
                53;人声“哦”;voice oohs;48;84;人声
                54;合成人声;synth voice;48;84;人声
                55;管弦乐齐奏;orchestra hit;36;96;弦乐
                56;小号;trumpet;55;82;铜管
                57;长号;trombone;40;72;铜管
                58;大号;tuba;28;58;铜管
                59;弱音小号;muted trumpet;55;82;铜管
                60;圆号;french horn;34;77;铜管
                61;铜管组;brass section;34;82;铜管
                62;合成铜管 1;synth brass 1;34;82;铜管
                63;合成铜管 2;synth brass 2;34;82;铜管
                64;高音萨克斯;soprano sax;58;87;簧管
                65;中音萨克斯;alto sax;49;80;簧管
                66;次中音萨克斯;tenor sax;44;75;簧管
                67;上低音萨克斯;baritone sax;36;68;簧管
                68;双簧管;oboe;58;91;簧管
                69;英国管;english horn;52;81;簧管
                70;大管;bassoon;34;75;簧管
                71;单簧管;clarinet;50;91;簧管
                72;短笛;piccolo;74;108;管乐
                73;长笛;flute;60;96;管乐
                74;竖笛;recorder;60;96;管乐
                75;排箫;pan flute;60;96;管乐
                76;吹瓶;blown bottle;60;96;管乐
                77;尺八;shakuhachi;60;96;管乐
                78;口哨;whistle;60;96;管乐
                79;陶笛;ocarina;60;96;管乐
                80;方波主音;lead 1 (square);24;108;合成
                81;锯齿主音;lead 2 (sawtooth);24;108;合成
                82;汽笛主音;lead 3 (calliope);24;108;合成
                83;气声主音;lead 4 (chiff);24;108;合成
                84;合成主音 5;lead 5 (charang);24;108;合成
                85;人声主音;lead 6 (voice);24;108;合成
                86;五度主音;lead 7 (fifths);24;108;合成
                87;贝斯主音;lead 8 (bass + lead);24;108;合成
                88;新时代 Pad;pad 1 (new age);24;108;合成
                89;暖 Pad;pad 2 (warm);24;108;合成
                90;复音 Pad;pad 3 (polysynth);24;108;合成
                91;合唱 Pad;pad 4 (choir);24;108;合成
                92;弓弦 Pad;pad 5 (bowed);24;108;合成
                93;金属 Pad;pad 6 (metallic);24;108;合成
                94;光晕 Pad;pad 7 (halo);24;108;合成
                95;扫频 Pad;pad 8 (sweep);24;108;合成
                96;雨声;fx 1 (rain);24;108;音效
                97;配乐;fx 2 (soundtrack);24;108;音效
                98;水晶;fx 3 (crystal);24;108;音效
                99;大气;fx 4 (atmosphere);24;108;音效
                100;明亮;fx 5 (brightness);24;108;音效
                101;妖怪;fx 6 (goblins);24;108;音效
                102;回声;fx 7 (echoes);24;108;音效
                103;科幻;fx 8 (sci-fi);24;108;音效
                104;西塔琴;sitar;48;84;民族
                105;班卓琴;banjo;43;84;民族
                106;三味线;shamisen;48;84;民族
                107;日本筝;koto;48;84;民族
                108;卡林巴;kalimba;60;96;民族
                109;风笛;bag pipe;55;84;民族
                110;乡村提琴;fiddle;55;103;民族
                111;唢呐(shanai);shanai;60;96;民族
                112;铃铛;tinkle bell;72;108;打击
                113;阿哥哥;agogo;60;96;打击
                114;钢鼓;steel drums;60;96;打击
                115;木鱼;woodblock;60;96;打击
                116;太鼓;taiko drum;36;60;打击
                117;旋律鼓;melodic tom;36;60;打击
                118;合成鼓;synth drum;36;60;打击
                119;反向镲;reverse cymbal;36;96;打击
                120;吉他品噪;guitar fret noise;24;108;音效
                121;呼吸声;breath noise;24;108;音效
                122;海浪;seashore;24;108;音效
                123;鸟鸣;bird tweet;24;108;音效
                124;电话铃;telephone ring;24;108;音效
                125;直升机;helicopter;24;108;音效
                126;掌声;applause;24;108;音效
                127;枪声;gunshot;24;108;音效
                128;二胡;erhu;55;103;民族
                129;古筝;guzheng;36;96;民族
                130;琵琶;pipa;48;96;民族
                131;笛子;dizi;60;96;民族
                132;马头琴;morin khuur;43;84;民族
                133;葫芦丝;hulusi;60;96;民族
                134;冬不拉;dombra;43;84;民族
                135;笙;sheng;55;91;民族
                136;扬琴;yangqin;48;96;民族
                137;洞箫;xiao;60;96;民族
                """;
        for (String line : data.split("\n")) {
            String text = line.trim();
            if (text.isEmpty()) {
                continue;
            }
            String[] fields = text.split(";");
            int program = Integer.parseInt(fields[0].trim());
            TABLE.add(new Info(program, fields[1].trim(), fields[2].trim(),
                    Integer.parseInt(fields[3].trim()), Integer.parseInt(fields[4].trim()), fields[5].trim()));
        }
    }

    private InstrumentTable() {
    }

    static List<Info> all() {
        return TABLE;
    }

    static Info of(int program) {
        for (Info info : TABLE) {
            if (info.program() == program) {
                return info;
            }
        }
        return new Info(program, "音色 " + (program + 1), "acoustic grand", 24, 108, "其他");
    }

    /** 把"73"、"flute"、"长笛" 这类输入解析成 GM program（0~127）。 */
    static int parseProgram(String text) {
        if (text == null) {
            return 0;
        }
        String value = text.trim();
        if (value.isEmpty()) {
            return 0;
        }
        try {
            return Math.max(0, Math.min(127, Integer.parseInt(value)));
        } catch (NumberFormatException ignored) {
            // 不是数字，按名字找
        }
        String lower = value.toLowerCase();
        for (Info info : TABLE) {
            if (info.english().toLowerCase().contains(lower)
                    || info.chinese().contains(value)
                    || info.family().toLowerCase().contains(lower)) {
                return info.program();
            }
        }
        return 0;
    }

    static String displayName(int program) {
        return of(program).chinese();
    }

    /** LilyPond 的 \set Staff.midiInstrument 只认 GM 名字。 */
    static String midiName(int program) {
        Info info = of(program);
        String english = info.english().toLowerCase(Locale.ROOT);
        if (english.startsWith("唢呐")) {
            return "shanai";
        }
        return english;
    }

    static String noteName(int pitch) {
        return NOTE_NAMES[Math.floorMod(pitch, 12)] + (Math.floorDiv(pitch, 12) - 1);
    }

    static double hz(int pitch) {
        return 440.0 * Math.pow(2.0, (pitch - 69) / 12.0);
    }

    /** 家族代表音色：超过 16 轨时把同家族的乐器并到它上面。 */
    static int familyAnchor(int program) {
        return switch (of(program).family()) {
            case "钢琴" -> 0;
            case "键盘" -> 11;
            case "风琴" -> 19;
            case "吉他" -> 25;
            case "贝斯" -> 33;
            case "弦乐" -> 48;
            case "铜管" -> 61;
            case "簧管" -> 65;
            case "管乐" -> 73;
            case "人声" -> 52;
            case "民族" -> 128;
            case "打击" -> 116;
            case "合成", "音效" -> 88;
            default -> 0;
        };
    }

    /** 音域到家族名的中文描述，给界面上显示用。 */
    static String rangeText(int program) {
        Info info = of(program);
        return noteName(info.low()) + " ~ " + noteName(info.high())
                + "（" + Math.round(info.lowHz()) + " – " + Math.round(info.highHz()) + " Hz）";
    }
}
