package cn.gkkstudio;

import javax.sound.midi.MidiSystem;
import javax.sound.midi.Receiver;
import javax.sound.midi.Sequencer;
import javax.sound.midi.Synthesizer;
import javax.sound.midi.Transmitter;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 高级模式：FL Studio 那种"钢琴卷帘 + 频谱"的选轨窗口。
 *
 * 左边是轨道列表（勾选框 + 音色 + 音符数），右边是所选轨道的钢琴卷帘：
 * 纵向是音高（左侧画琴键刻度），横向是时间，音符画成小块；
 * 背景铺一层整首歌的频谱，播放时有黄色光标跟着走。
 */
final class TrackPicker {

    private static final Color BACKGROUND = new Color(0x12121A);
    private static final Color PANEL = new Color(0x1C1C26);
    private static final Color GRID = new Color(0x2A2A38);
    private static final Color GRID_STRONG = new Color(0x3A3A4C);
    private static final Color TEXT = new Color(0xE8E8F2);
    private static final Color MUTED = new Color(0x8A8AA0);
    private static final Color ACCENT = new Color(0x9B6BFF);
    private static final Color[] TRACK_COLORS = {
            new Color(0x9B6BFF), new Color(0x46D39A), new Color(0x54A0FF),
            new Color(0xFFB454), new Color(0xFF6B8B), new Color(0x3EDBD3),
            new Color(0xC084FC), new Color(0x9AE66E)
    };

    private TrackPicker() {
    }

    /** 打开选轨窗口；返回选中的轨道，取消返回 null。 */
    static List<Score.Part> pick(Component parent, Score score, Path audio, Path ffmpeg) {
        java.awt.Window owner = parent == null ? null : SwingUtilities.getWindowAncestor(parent);
        JDialog dialog = new JDialog(owner, "选择要保留的轨道", JDialog.ModalityType.APPLICATION_MODAL);
        dialog.setSize(1120, 680);
        dialog.setLocationRelativeTo(parent);

        List<TrackRow> rows = new ArrayList<>();
        List<Score.Part> parts = new ArrayList<>(score.nonEmpty());
        for (int index = 0; index < parts.size(); index++) {
            rows.add(new TrackRow(parts.get(index), TRACK_COLORS[index % TRACK_COLORS.length]));
        }
        double totalSeconds = Math.max(1, score.seconds());

        TrackList trackList = new TrackList(rows);
        PianoRoll roll = new PianoRoll(rows, totalSeconds, score.bpm, audio, ffmpeg);
        trackList.setRoll(roll);

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBackground(BACKGROUND);
        root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JLabel title = new JLabel("左：轨道（勾选要保留的）· 右：钢琴卷帘 + 频谱 · 双击轨道试听单轨");
        title.setForeground(MUTED);

        JButton play = button("▶ 试听所选", true);
        JButton stop = button("■ 停止", false);
        JButton all = button("全选", false);
        JButton none = button("全不选", false);
        JLabel clock = new JLabel("0:00 / " + clock(totalSeconds));
        clock.setForeground(MUTED);
        clock.setFont(clock.getFont().deriveFont(Font.PLAIN, 12.0f));

        JPanel transport = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        transport.setOpaque(false);
        transport.add(play);
        transport.add(stop);
        transport.add(all);
        transport.add(none);
        transport.add(Box.createHorizontalStrut(12));
        transport.add(clock);

        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(title, BorderLayout.WEST);
        top.add(transport, BorderLayout.EAST);

        JScrollPane listScroll = new JScrollPane(trackList);
        listScroll.setBorder(BorderFactory.createLineBorder(GRID));
        listScroll.getViewport().setBackground(PANEL);
        listScroll.setPreferredSize(new Dimension(300, 0));

        JScrollPane rollScroll = new JScrollPane(roll);
        rollScroll.setBorder(BorderFactory.createLineBorder(GRID));
        rollScroll.getViewport().setBackground(PANEL);

        JButton ok = button("就用这些轨道", true);
        JButton cancel = button("取消", false);
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        bottom.setOpaque(false);
        bottom.add(cancel);
        bottom.add(ok);

        root.add(top, BorderLayout.NORTH);
        root.add(listScroll, BorderLayout.WEST);
        root.add(rollScroll, BorderLayout.CENTER);
        root.add(bottom, BorderLayout.SOUTH);
        dialog.setContentPane(root);

        final Sequencer[] sequencer = new Sequencer[1];
        final Synthesizer[] synth = new Synthesizer[1];
        final Timer[] timer = new Timer[1];

        Runnable stopPlayback = () -> {
            if (timer[0] != null) {
                timer[0].stop();
                timer[0] = null;
            }
            if (sequencer[0] != null) {
                try {
                    sequencer[0].stop();
                    sequencer[0].close();
                } catch (Exception ignored) {
                    // 忽略
                }
                sequencer[0] = null;
            }
            if (synth[0] != null) {
                try {
                    synth[0].close();
                } catch (Exception ignored) {
                    // 忽略
                }
                synth[0] = null;
            }
            roll.setProgress(0);
            clock.setText("0:00 / " + clock(totalSeconds));
        };

        java.util.function.Consumer<List<Score.Part>> startPlayback = chosen -> {
            try {
                stopPlayback.run();
                if (chosen.isEmpty()) {
                    clock.setText("没有勾选任何轨道");
                    return;
                }
                Score preview = new Score();
                preview.resolution = score.resolution;
                preview.bpm = score.bpm;
                preview.parts.addAll(chosen);
                Path temp = Files.createTempFile("format-workshop-preview-", ".mid");
                preview.save(temp);

                // Sequencer 默认不接设备，必须显式接上合成器才会出声
                Sequencer player = MidiSystem.getSequencer(false);
                player.open();
                player.setSequence(MidiSystem.getSequence(temp.toFile()));
                Synthesizer synthesizer = MidiSystem.getSynthesizer();
                synthesizer.open();
                Transmitter transmitter = player.getTransmitter();
                Receiver receiver = synthesizer.getReceiver();
                transmitter.setReceiver(receiver);

                player.setTempoInBPM((float) (score.bpm > 0 ? score.bpm : 120));
                player.start();
                sequencer[0] = player;
                synth[0] = synthesizer;

                Timer ticker = new Timer(40, tick -> {
                    double seconds = player.getMicrosecondPosition() / 1_000_000.0;
                    roll.setProgress(seconds);
                    clock.setText(clock(seconds) + " / " + clock(totalSeconds));
                });
                ticker.start();
                timer[0] = ticker;
            } catch (Exception error) {
                clock.setText("试听失败：" + error.getMessage());
            }
        };

        play.addActionListener(event -> startPlayback.accept(selected(rows)));
        stop.addActionListener(event -> stopPlayback.run());
        all.addActionListener(event -> {
            rows.forEach(row -> row.checked = true);
            trackList.repaint();
            roll.repaint();
        });
        none.addActionListener(event -> {
            rows.forEach(row -> row.checked = false);
            trackList.repaint();
            roll.repaint();
        });
        trackList.onSolo = row -> {
            rows.forEach(other -> other.checked = other == row);
            trackList.repaint();
            roll.setFocusRow(row);
            roll.repaint();
            startPlayback.accept(List.of(row.part));
        };

        final List<Score.Part>[] result = new List[]{null};
        ok.addActionListener(event -> {
            stopPlayback.run();
            result[0] = selected(rows);
            dialog.dispose();
        });
        cancel.addActionListener(event -> {
            stopPlayback.run();
            dialog.dispose();
        });
        dialog.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosed(java.awt.event.WindowEvent event) {
                stopPlayback.run();
            }
        });

        dialog.setVisible(true);
        return result[0];
    }

    private static List<Score.Part> selected(List<TrackRow> rows) {
        List<Score.Part> picked = new ArrayList<>();
        for (TrackRow row : rows) {
            if (row.checked) {
                picked.add(row.part);
            }
        }
        return picked;
    }

    private static JButton button(String text, boolean primary) {
        JButton button = new JButton(text);
        button.setFocusPainted(false);
        button.setFont(button.getFont().deriveFont(Font.PLAIN, 13.0f));
        if (primary) {
            button.setBackground(ACCENT);
            button.setForeground(Color.WHITE);
        } else {
            button.setBackground(new Color(0x2C2C3C));
            button.setForeground(TEXT);
        }
        button.setBorder(BorderFactory.createEmptyBorder(8, 16, 8, 16));
        return button;
    }

    private static String clock(double seconds) {
        int total = (int) Math.max(0, seconds);
        return String.format("%d:%02d", total / 60, total % 60);
    }

    private static String noteName(int pitch) {
        String[] names = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
        return names[((pitch % 12) + 12) % 12] + (pitch / 12 - 1);
    }

    /** 一条轨道的界面状态。 */
    private static final class TrackRow {
        final Score.Part part;
        final Color color;
        boolean checked = true;

        TrackRow(Score.Part part, Color color) {
            this.part = part;
            this.color = color;
        }

        String name() {
            return this.part.name == null ? "轨道" : this.part.name;
        }

        String detail() {
            return InstrumentTable.displayName(this.part.program) + " · " + this.part.notes.size() + " 音";
        }
    }

    /** 左侧轨道列表：勾选框 + 名字 + 音色/音符数；单击切换勾选，双击试听单轨。 */
    private static final class TrackList extends JPanel {
        private static final int ROW_HEIGHT = 52;
        private final List<TrackRow> rows;
        private PianoRoll roll;
        java.util.function.Consumer<TrackRow> onSolo;

        TrackList(List<TrackRow> rows) {
            this.rows = rows;
            setBackground(PANEL);
            setPreferredSize(new Dimension(292, Math.max(200, rows.size() * ROW_HEIGHT + 10)));
            addMouseListener(new java.awt.event.MouseAdapter() {
                @Override
                public void mouseClicked(java.awt.event.MouseEvent event) {
                    int index = event.getY() / ROW_HEIGHT;
                    if (index < 0 || index >= TrackList.this.rows.size()) {
                        return;
                    }
                    TrackRow row = TrackList.this.rows.get(index);
                    if (event.getClickCount() == 2 && TrackList.this.onSolo != null) {
                        TrackList.this.onSolo.accept(row);
                        return;
                    }
                    row.checked = !row.checked;
                    if (TrackList.this.roll != null) {
                        TrackList.this.roll.setFocusRow(null);
                    }
                    repaint();
                    if (TrackList.this.roll != null) {
                        TrackList.this.roll.repaint();
                    }
                }
            });
        }

        void setRoll(PianoRoll roll) {
            this.roll = roll;
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            for (int index = 0; index < this.rows.size(); index++) {
                TrackRow row = this.rows.get(index);
                int y = index * ROW_HEIGHT;
                g.setColor(new Color(0x232330));
                g.fillRoundRect(8, y + 8, getWidth() - 16, ROW_HEIGHT - 14, 8, 8);
                g.setColor(row.checked ? row.color : new Color(0x3A3A4C));
                g.fillRoundRect(18, y + ROW_HEIGHT / 2 - 7, 14, 14, 4, 4);
                g.setColor(row.checked ? TEXT : MUTED);
                g.setFont(g.getFont().deriveFont(Font.PLAIN, 12.5f));
                g.drawString(trim(row.name(), 16), 42, y + 24);
                g.setColor(MUTED);
                g.setFont(g.getFont().deriveFont(Font.PLAIN, 10.5f));
                g.drawString(row.detail(), 42, y + 38);
                int barWidth = Math.min(60, 8 + row.part.notes.size() / 40);
                g.setColor(row.checked ? row.color : new Color(0x40404F));
                g.fillRoundRect(getWidth() - 78, y + 26, barWidth, 6, 3, 3);
            }
            g.dispose();
        }

        private static String trim(String text, int limit) {
            return text.length() <= limit ? text : text.substring(0, limit - 1) + "…";
        }
    }

    /** 右侧钢琴卷帘：纵向音高、横向时间、背景频谱。 */
    private static final class PianoRoll extends JPanel {
        private static final int KEY_WIDTH = 54;
        private static final int TOP = 22;

        private final List<TrackRow> rows;
        private final double totalSeconds;
        private final double bpm;
        private BufferedImage spectrum;
        private double progressSeconds;
        private TrackRow focusRow;

        PianoRoll(List<TrackRow> rows, double totalSeconds, double bpm, Path audio, Path ffmpeg) {
            this.rows = rows;
            this.totalSeconds = totalSeconds;
            this.bpm = bpm;
            setBackground(PANEL);
            setPreferredSize(new Dimension(760, 560));
            if (audio != null && ffmpeg != null && Files.isRegularFile(audio)) {
                loadSpectrum(audio, ffmpeg);
            }
        }

        void setProgress(double seconds) {
            this.progressSeconds = Math.max(0, seconds);
            repaint();
        }

        void setFocusRow(TrackRow row) {
            this.focusRow = row;
        }

        private void loadSpectrum(Path audio, Path ffmpeg) {
            try {
                Path png = Files.createTempFile("format-workshop-spectrum-", ".png");
                Process process = new ProcessBuilder(ffmpeg.toString(), "-y", "-hide_banner",
                        "-loglevel", "error", "-i", audio.toString(),
                        "-lavfi", "showspectrumpic=s=900x420:legend=disabled:scale=log",
                        png.toString()).redirectErrorStream(true).start();
                process.waitFor();
                if (Files.isRegularFile(png)) {
                    this.spectrum = javax.imageio.ImageIO.read(png.toFile());
                }
                Files.deleteIfExists(png);
            } catch (Exception ignored) {
                // 没频谱也能看音符
            }
        }

        private int lowPitch() {
            int low = 127;
            for (TrackRow row : this.rows) {
                if (!row.checked) {
                    continue;
                }
                for (Score.Note note : row.part.notes) {
                    low = Math.min(low, note.pitch());
                }
            }
            if (low > 100) {
                low = 48;
            }
            return Math.max(0, (low / 12) * 12 - 2);
        }

        private int highPitch() {
            int high = 0;
            for (TrackRow row : this.rows) {
                if (!row.checked) {
                    continue;
                }
                for (Score.Note note : row.part.notes) {
                    high = Math.max(high, note.pitch());
                }
            }
            if (high < 24) {
                high = 84;
            }
            return Math.min(127, (high / 12) * 12 + 14);
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int width = getWidth();
            int height = getHeight();
            int low = lowPitch();
            int high = highPitch();
            if (high <= low) {
                high = low + 12;
            }
            int semitones = high - low;
            int gridTop = TOP;
            int gridHeight = Math.max(60, height - TOP - 6);
            int gridLeft = KEY_WIDTH;
            int gridWidth = Math.max(80, width - KEY_WIDTH - 4);
            double rowHeight = gridHeight / (double) semitones;

            if (this.spectrum != null) {
                g.setComposite(java.awt.AlphaComposite.SrcOver.derive(0.28f));
                g.drawImage(this.spectrum, gridLeft, gridTop, gridWidth, gridHeight, null);
                g.setComposite(java.awt.AlphaComposite.SrcOver);
            }

            g.setFont(g.getFont().deriveFont(Font.PLAIN, 9.0f));
            for (int pitch = low; pitch <= high; pitch++) {
                int y = gridTop + (int) ((high - pitch) * rowHeight);
                boolean isC = pitch % 12 == 0;
                g.setColor(isC ? GRID_STRONG : GRID);
                g.drawLine(gridLeft, y, gridLeft + gridWidth, y);
                if (isC) {
                    g.setColor(new Color(0x2E2E3C));
                    g.fillRect(0, y - (int) rowHeight + 1, KEY_WIDTH - 2, (int) rowHeight - 1);
                    g.setColor(MUTED);
                    g.drawString(noteName(pitch), 6, y + 3);
                }
            }

            g.setColor(MUTED);
            g.setFont(g.getFont().deriveFont(Font.PLAIN, 9.5f));
            for (int step = 0; step <= 10; step++) {
                int x = gridLeft + gridWidth * step / 10;
                g.setColor(GRID_STRONG);
                g.drawLine(x, gridTop, x, gridTop + gridHeight);
                g.setColor(MUTED);
                g.drawString(clock(this.totalSeconds * step / 10.0), x + 3, TOP - 6);
            }

            for (TrackRow row : this.rows) {
                if (!row.checked) {
                    continue;
                }
                boolean dim = this.focusRow != null && this.focusRow != row;
                g.setColor(dim ? withAlpha(row.color, 0.25f) : row.color);
                for (Score.Note note : row.part.notes) {
                    double secondsPerTick = 60.0 / (this.bpm * 480.0);
                    double start = note.start() * secondsPerTick;
                    double length = Math.max(0.04, note.duration() * secondsPerTick);
                    int x = gridLeft + (int) (gridWidth * (start / this.totalSeconds));
                    int w = Math.max(2, (int) (gridWidth * (length / this.totalSeconds)));
                    int y = gridTop + (int) ((high - note.pitch()) * rowHeight);
                    int h = Math.max(2, (int) Math.ceil(rowHeight) - 1);
                    g.fillRoundRect(x, y, w, h, 3, 3);
                }
            }

            if (this.progressSeconds > 0) {
                int x = gridLeft + (int) (gridWidth
                        * Math.min(1, this.progressSeconds / this.totalSeconds));
                g.setColor(new Color(0xFFD54A));
                g.setStroke(new BasicStroke(1.6f));
                g.drawLine(x, gridTop, x, gridTop + gridHeight);
            }
            g.dispose();
        }

        private static Color withAlpha(Color color, float alpha) {
            return new Color(color.getRed(), color.getGreen(), color.getBlue(),
                    Math.round(255 * alpha));
        }
    }
}
