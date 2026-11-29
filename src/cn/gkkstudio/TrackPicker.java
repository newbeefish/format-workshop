package cn.gkkstudio;

import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequencer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.table.AbstractTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 高级模式：处理完之后，把每条轨道列出来，勾选要保留的，能试听、能看频谱。
 *
 * 有点像 DAW 的轨道面板，但只做"选轨 + 试听 + 看频谱"三件事。
 */
final class TrackPicker {

    private TrackPicker() {
    }

    /** 打开选轨窗口；返回选中的轨道，取消返回 null。 */
    static List<Score.Part> pick(Component parent, Score score, Path audio, Path ffmpeg) {
        java.awt.Window owner = parent == null ? null : SwingUtilities.getWindowAncestor(parent);
        JDialog dialog = new JDialog(owner, "选择要保留的轨道",
                JDialog.ModalityType.APPLICATION_MODAL);
        dialog.setSize(980, 560);
        dialog.setLocationRelativeTo(parent);

        List<Score.Part> parts = new ArrayList<>(score.nonEmpty());
        TrackTableModel model = new TrackTableModel(parts);
        JTable table = new JTable(model);
        table.setRowHeight(26);
        table.getTableHeader().setReorderingAllowed(false);
        table.getColumnModel().getColumn(0).setMaxWidth(46);

        JScrollPane tableScroll = new JScrollPane(table);
        JPanel left = new JPanel(new BorderLayout(0, 8));
        left.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 8));
        JLabel hint = new JLabel("勾选要保留的轨道（可多选），右边是整首歌的频谱");
        hint.setForeground(UiKit.MUTED);
        left.add(hint, BorderLayout.NORTH);
        left.add(tableScroll, BorderLayout.CENTER);

        SpectrogramPanel spectrogram = new SpectrogramPanel(audio, ffmpeg);
        JPanel right = new JPanel(new BorderLayout(0, 8));
        right.setBorder(BorderFactory.createEmptyBorder(14, 8, 14, 14));
        right.add(spectrogram, BorderLayout.CENTER);

        JButton play = UiKit.secondaryButton("试听所选");
        JButton stop = UiKit.secondaryButton("停止");
        JButton all = UiKit.secondaryButton("全选");
        JButton none = UiKit.secondaryButton("全不选");
        JButton ok = new JButton("就用这些轨道");
        JButton cancel = UiKit.secondaryButton("取消");

        JPanel playRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        playRow.setOpaque(false);
        playRow.add(play);
        playRow.add(stop);
        playRow.add(all);
        playRow.add(none);
        right.add(playRow, BorderLayout.NORTH);

        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 10));
        bottom.add(cancel);
        bottom.add(ok);

        JPanel root = new JPanel(new BorderLayout());
        root.add(left, BorderLayout.CENTER);
        root.add(right, BorderLayout.EAST);
        root.add(bottom, BorderLayout.SOUTH);
        right.setPreferredSize(new Dimension(560, 0));
        dialog.setContentPane(root);

        final Sequencer[] sequencer = new Sequencer[1];
        final Timer[] clock = new Timer[1];
        all.addActionListener(event -> model.setAll(true));
        none.addActionListener(event -> model.setAll(false));
        play.addActionListener(event -> {
            try {
                stopPlayback(sequencer, clock, spectrogram);
                List<Score.Part> selected = model.selected();
                if (selected.isEmpty()) {
                    return;
                }
                Score preview = new Score();
                preview.resolution = score.resolution;
                preview.bpm = score.bpm;
                preview.parts.addAll(selected);
                Path temp = Files.createTempFile("format-workshop-preview-", ".mid");
                preview.save(temp);
                Sequencer player = MidiSystem.getSequencer(false);
                player.open();
                player.setSequence(MidiSystem.getSequence(temp.toFile()));
                player.setTempoInBPM((float) (score.bpm > 0 ? score.bpm : 120));
                player.start();
                sequencer[0] = player;
                Timer timer = new Timer(50, tick -> {
                    long micro = player.getMicrosecondPosition();
                    double seconds = micro / 1_000_000.0;
                    double total = player.getMicrosecondLength() / 1_000_000.0;
                    spectrogram.setProgress(total <= 0 ? 0 : seconds / total);
                });
                timer.start();
                clock[0] = timer;
            } catch (Exception error) {
                // 试听失败不影响选轨
            }
        });
        stop.addActionListener(event -> stopPlayback(sequencer, clock, spectrogram));

        final List<Score.Part>[] result = new List[]{null};
        ok.addActionListener(event -> {
            stopPlayback(sequencer, clock, spectrogram);
            result[0] = model.selected();
            dialog.dispose();
        });
        cancel.addActionListener(event -> {
            stopPlayback(sequencer, clock, spectrogram);
            dialog.dispose();
        });
        dialog.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosed(java.awt.event.WindowEvent event) {
                stopPlayback(sequencer, clock, spectrogram);
            }
        });

        dialog.setVisible(true);
        return result[0];
    }

    private static void stopPlayback(Sequencer[] sequencer, Timer[] clock, SpectrogramPanel panel) {
        if (clock[0] != null) {
            clock[0].stop();
            clock[0] = null;
        }
        if (sequencer[0] != null) {
            try {
                sequencer[0].stop();
                sequencer[0].close();
            } catch (Exception ignored) {
                // 关不掉就算了
            }
            sequencer[0] = null;
        }
        panel.setProgress(0);
    }

    /** 轨道表格：第一列勾选框，其余是名字、音色、音数、音域。 */
    private static final class TrackTableModel extends AbstractTableModel {
        private final List<Score.Part> parts;
        private final boolean[] checked;

        TrackTableModel(List<Score.Part> parts) {
            this.parts = parts;
            this.checked = new boolean[parts.size()];
            for (int index = 0; index < this.checked.length; index++) {
                this.checked[index] = true;
            }
        }

        @Override
        public int getRowCount() {
            return this.parts.size();
        }

        @Override
        public int getColumnCount() {
            return 5;
        }

        @Override
        public String getColumnName(int column) {
            return switch (column) {
                case 0 -> "";
                case 1 -> "轨道";
                case 2 -> "音色";
                case 3 -> "音符数";
                default -> "音域";
            };
        }

        @Override
        public Class<?> getColumnClass(int column) {
            return column == 0 ? Boolean.class : String.class;
        }

        @Override
        public boolean isCellEditable(int row, int column) {
            return column == 0;
        }

        @Override
        public Object getValueAt(int row, int column) {
            Score.Part part = this.parts.get(row);
            return switch (column) {
                case 0 -> this.checked[row];
                case 1 -> part.name;
                case 2 -> InstrumentTable.displayName(part.program);
                case 3 -> String.valueOf(part.notes.size());
                default -> range(part);
            };
        }

        @Override
        public void setValueAt(Object value, int row, int column) {
            if (column == 0) {
                this.checked[row] = Boolean.TRUE.equals(value);
                fireTableCellUpdated(row, column);
            }
        }

        void setAll(boolean value) {
            for (int index = 0; index < this.checked.length; index++) {
                this.checked[index] = value;
            }
            fireTableDataChanged();
        }

        List<Score.Part> selected() {
            List<Score.Part> picked = new ArrayList<>();
            for (int index = 0; index < this.parts.size(); index++) {
                if (this.checked[index]) {
                    picked.add(this.parts.get(index));
                }
            }
            return picked;
        }

        private static String range(Score.Part part) {
            int min = 127;
            int max = 0;
            for (Score.Note note : part.notes) {
                min = Math.min(min, note.pitch());
                max = Math.max(max, note.pitch());
            }
            if (min > max) {
                return "—";
            }
            return InstrumentTable.noteName(min) + " ~ " + InstrumentTable.noteName(max);
        }
    }

    /** 频谱面板：用 ffmpeg 生成一张频谱图，播放时在上面画一条进度线。 */
    private static final class SpectrogramPanel extends JPanel {
        private final Path audio;
        private BufferedImage image;
        private double progress;

        SpectrogramPanel(Path audio, Path ffmpeg) {
            this.audio = audio;
            setBackground(new Color(0x101018));
            setBorder(BorderFactory.createLineBorder(new Color(0x2A2A38)));
            if (audio != null && Files.isRegularFile(audio) && ffmpeg != null) {
                load(audio, ffmpeg);
            }
        }

        private void load(Path source, Path ffmpeg) {
            try {
                Path png = Files.createTempFile("format-workshop-spectrum-", ".png");
                Process process = new ProcessBuilder(ffmpeg.toString(), "-y", "-hide_banner",
                        "-loglevel", "error", "-i", source.toString(),
                        "-lavfi", "showspectrumpic=s=540x360:legend=disabled:scale=log",
                        png.toString()).redirectErrorStream(true).start();
                process.waitFor();
                if (Files.isRegularFile(png)) {
                    this.image = javax.imageio.ImageIO.read(png.toFile());
                }
                Files.deleteIfExists(png);
            } catch (Exception ignored) {
                // 没有频谱图也能选轨
            }
        }

        void setProgress(double value) {
            this.progress = Math.max(0, Math.min(1, value));
            repaint();
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            Graphics2D g = (Graphics2D) graphics.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            if (this.image == null) {
                g.setColor(new Color(0x8A8AA0));
                g.drawString("没有可用的频谱（导入的 MIDI 没有音频）", 16, 24);
                g.dispose();
                return;
            }
            int width = getWidth();
            int height = getHeight();
            double scale = Math.min(width / (double) this.image.getWidth(),
                    height / (double) this.image.getHeight());
            int drawWidth = (int) (this.image.getWidth() * scale);
            int drawHeight = (int) (this.image.getHeight() * scale);
            int x = (width - drawWidth) / 2;
            int y = (height - drawHeight) / 2;
            g.drawImage(this.image, x, y, drawWidth, drawHeight, null);
            if (this.progress > 0) {
                int lineX = x + (int) (drawWidth * this.progress);
                g.setColor(new Color(0xFFD54A));
                g.drawLine(lineX, y, lineX, y + drawHeight);
            }
            g.dispose();
        }

        @Override
        public Dimension getPreferredSize() {
            return new Dimension(540, 360);
        }
    }
}
