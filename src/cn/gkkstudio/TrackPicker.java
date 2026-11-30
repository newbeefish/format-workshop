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
 * 高级模式：DAW 风格的轨道选择器。
 *
 * 左边是轨道名和勾选框，右边是一条时间轴：每轨的音符按时间画成彩色竖线，
 * 背景铺一层整首歌的频谱，播放时有一条竖线跟着走。
 */
final class TrackPicker {

    private static final Color BACKGROUND = new Color(0x14141C);
    private static final Color PANEL = new Color(0x1E1E28);
    private static final Color ROW_ALT = new Color(0x232330);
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
        dialog.setSize(1080, 620);
        dialog.setLocationRelativeTo(parent);

        List<TrackRow> rows = new ArrayList<>();
        List<Score.Part> parts = new ArrayList<>(score.nonEmpty());
        for (int index = 0; index < parts.size(); index++) {
            rows.add(new TrackRow(parts.get(index), TRACK_COLORS[index % TRACK_COLORS.length]));
        }
        double totalSeconds = Math.max(1, score.seconds());
        Timeline timeline = new Timeline(rows, totalSeconds, audio, ffmpeg);

        JPanel root = new JPanel(new BorderLayout(0, 8));
        root.setBackground(BACKGROUND);
        root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JLabel title = new JLabel("轨道 · 点左边勾选，双击右侧只试听这一轨");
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

        JScrollPane scroll = new JScrollPane(timeline);
        scroll.setBorder(BorderFactory.createLineBorder(new Color(0x2C2C3C)));
        scroll.getViewport().setBackground(PANEL);

        JButton ok = button("就用这些轨道", true);
        JButton cancel = button("取消", false);
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        bottom.setOpaque(false);
        bottom.add(cancel);
        bottom.add(ok);

        root.add(top, BorderLayout.NORTH);
        root.add(scroll, BorderLayout.CENTER);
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
            timeline.setProgress(0);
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

                // 关键： Sequencer 默认只是"空转"，必须接上合成器才会出声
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
                    timeline.setProgress(seconds);
                    clock.setText(clock(seconds) + " / " + clock(totalSeconds));
                });
                ticker.start();
                timer[0] = ticker;
            } catch (Exception error) {
                clock.setText("试听失败：" + error.getMessage());
            }
        };

        play.addActionListener(event -> startPlayback.accept(selected(rows)));
        timeline.setSoloAction(row -> {
            rows.forEach(other -> other.checked = other == row);
            timeline.repaint();
            startPlayback.accept(List.of(row.part));
        });
        stop.addActionListener(event -> stopPlayback.run());
        all.addActionListener(event -> {
            rows.forEach(row -> row.checked = true);
            timeline.repaint();
        });
        none.addActionListener(event -> {
            rows.forEach(row -> row.checked = false);
            timeline.repaint();
        });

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

    /** 时间轴：频谱背景 + 每轨音符 + 播放光标。 */
    private static final class Timeline extends JPanel {
        private static final int ROW_HEIGHT = 46;
        private static final int HEADER_WIDTH = 210;
        private static final int TOP = 24;

        private final List<TrackRow> rows;
        private final double totalSeconds;
        private BufferedImage spectrum;
        private double progressSeconds;

        Timeline(List<TrackRow> rows, double totalSeconds, Path audio, Path ffmpeg) {
            this.rows = rows;
            this.totalSeconds = totalSeconds;
            setBackground(PANEL);
            setPreferredSize(new Dimension(1040, Math.max(220, rows.size() * ROW_HEIGHT + TOP + 10)));
            if (audio != null && ffmpeg != null && Files.isRegularFile(audio)) {
                loadSpectrum(audio, ffmpeg);
            }
            addMouseListener(new java.awt.event.MouseAdapter() {
                @Override
                public void mouseClicked(java.awt.event.MouseEvent event) {
                    int index = (event.getY() - TOP) / ROW_HEIGHT;
                    if (index < 0 || index >= Timeline.this.rows.size()) {
                        return;
                    }
                    TrackRow row = Timeline.this.rows.get(index);
                    if (event.getX() < HEADER_WIDTH) {
                        row.checked = !row.checked;
                        repaint();
                    } else if (event.getClickCount() == 2 && Timeline.this.soloAction != null) {
                        Timeline.this.soloAction.accept(row);
                    }
                }
            });
        }

        private java.util.function.Consumer<TrackRow> soloAction;

        void setSoloAction(java.util.function.Consumer<TrackRow> action) {
            this.soloAction = action;
        }

        void setProgress(double seconds) {
            this.progressSeconds = Math.max(0, seconds);
            repaint();
        }

        private void loadSpectrum(Path audio, Path ffmpeg) {
            try {
                Path png = Files.createTempFile("format-workshop-spectrum-", ".png");
                Process process = new ProcessBuilder(ffmpeg.toString(), "-y", "-hide_banner",
                        "-loglevel", "error", "-i", audio.toString(),
                        "-lavfi", "showspectrumpic=s=900x260:legend=disabled:scale=log",
                        png.toString()).redirectErrorStream(true).start();
                process.waitFor();
                if (Files.isRegularFile(png)) {
                    this.spectrum = javax.imageio.ImageIO.read(png.toFile());
                }
                Files.deleteIfExists(png);
            } catch (Exception ignored) {
                // 没频谱也能用
            }
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int width = getWidth();
            int height = getHeight();
            int trackWidth = Math.max(50, width - HEADER_WIDTH);

            g.setColor(new Color(0x181822));
            g.fillRect(HEADER_WIDTH, 0, trackWidth, height);

            if (this.spectrum != null) {
                g.setComposite(java.awt.AlphaComposite.SrcOver.derive(0.30f));
                g.drawImage(this.spectrum, HEADER_WIDTH, TOP, trackWidth, height - TOP, null);
                g.setComposite(java.awt.AlphaComposite.SrcOver);
            }

            g.setColor(new Color(0x3A3A4C));
            g.drawLine(HEADER_WIDTH, TOP - 1, width, TOP - 1);
            g.setFont(g.getFont().deriveFont(Font.PLAIN, 10.0f));
            for (int step = 0; step <= 10; step++) {
                int x = HEADER_WIDTH + trackWidth * step / 10;
                g.drawLine(x, TOP - 5, x, TOP - 1);
                if (step % 2 == 0) {
                    g.setColor(MUTED);
                    g.drawString(clock(this.totalSeconds * step / 10.0), x + 3, TOP - 8);
                    g.setColor(new Color(0x3A3A4C));
                }
            }

            for (int index = 0; index < this.rows.size(); index++) {
                TrackRow row = this.rows.get(index);
                int y = TOP + index * ROW_HEIGHT;
                if (index % 2 == 1) {
                    g.setColor(ROW_ALT);
                    g.fillRect(0, y, width, ROW_HEIGHT);
                }

                // 勾选框
                g.setColor(row.checked ? row.color : new Color(0x3A3A4C));
                g.fillRoundRect(10, y + ROW_HEIGHT / 2 - 8, 16, 16, 4, 4);
                // 色条
                g.fillRoundRect(34, y + 12, 4, ROW_HEIGHT - 24, 2, 2);

                g.setColor(row.checked ? TEXT : MUTED);
                g.setFont(g.getFont().deriveFont(Font.PLAIN, 12.0f));
                g.drawString(trim(row.name(), 13), 46, y + 20);
                g.setColor(MUTED);
                g.setFont(g.getFont().deriveFont(Font.PLAIN, 10.0f));
                g.drawString(row.detail(), 46, y + 33);
                g.setFont(g.getFont().deriveFont(Font.PLAIN, 10.0f));

                // 音符：按时间画竖线，画的密度代表这一轨在这一段的活跃度
                int barTop = y + 10;
                int barHeight = ROW_HEIGHT - 20;
                double secondsPerTick = 60.0 / (Math.max(120.0, 1.0) * 480.0);
                for (Score.Note note : row.part.notes) {
                    double seconds = note.start() * secondsPerTick;
                    double ratio = seconds / this.totalSeconds;
                    if (ratio < 0 || ratio > 1) {
                        continue;
                    }
                    int x = HEADER_WIDTH + (int) (trackWidth * ratio);
                    g.setColor(row.checked ? row.color : new Color(0x40404F));
                    g.drawLine(x, barTop + 2, x, barTop + barHeight - 2);
                }

                g.setColor(new Color(0x26, 0x26, 0x34));
                g.drawLine(0, y + ROW_HEIGHT - 1, width, y + ROW_HEIGHT - 1);
            }

            if (this.progressSeconds > 0) {
                int x = HEADER_WIDTH + (int) (trackWidth
                        * Math.min(1, this.progressSeconds / this.totalSeconds));
                g.setColor(new Color(0xFFD54A));
                g.setStroke(new BasicStroke(1.6f));
                g.drawLine(x, TOP - 4, x, height);
            }
            g.dispose();
        }

        private static String trim(String text, int limit) {
            return text.length() <= limit ? text : text.substring(0, limit - 1) + "…";
        }
    }
}
