package cn.gkkstudio;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;

/**
 * 扒谱板块：拖入音频 → 引擎分离声部并转写 → 导出 MIDI / MusicXML / ABC / LilyPond / 简谱。
 *
 * <p>引擎在 {@code app\engine}（便携 Python + 模型），进度靠读它的 {@code ##PROGRESS} 行。
 */
final class ScoreView extends JPanel implements BoardView {

    private final Path rootDirectory;
    private final SystemCapabilities.Toolchain tools;

    private final DefaultTableModel model = new DefaultTableModel(new Object[]{"文件", "大小", "状态", "进度"}, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable table = new JTable(this.model);
    private final List<Path> queue = new ArrayList<>();

    private final JComboBox<ScoreEngine.Quality> qualityBox = new JComboBox<>();
    private final JComboBox<String> stemsBox = new JComboBox<>(new String[]{"单轨（混音一起扒·最快）", "2 声部（人声 / 伴奏）",
            "4 声部（人声 / 鼓 / 贝斯 / 其他）", "6 声部（+ 吉他 / 钢琴）"});
    private final JComboBox<String> mergeBox = new JComboBox<>(new String[]{"全部保留", "合并到 16 轨", "合并到 8 轨", "合并到 4 轨"});
    private final JSpinner threadsSpinner = new JSpinner(new SpinnerNumberModel(defaultThreads(), 1, 128, 1));
    private final JCheckBox vocalBox = new JCheckBox("保留人声轨", true);
    private final JCheckBox vocalAudioBox = new JCheckBox("导出纯净人声（WAV）", false);
    private final JCheckBox stemPickBox = new JCheckBox("单独导出乐器…", false);
    /** "单独导出乐器…"时候选中的声部。 */
    private final java.util.Set<String> pickedStems = new java.util.LinkedHashSet<>(
            java.util.List.of("drums", "bass", "other"));
    /** 选中的乐器是否合成一份文件。 */
    private boolean mergePicked = true;
    private final JCheckBox melodyBox = new JCheckBox("只要主旋律（单声部，适合认歌）", false);
    private final JCheckBox advancedBox = new JCheckBox("高级：跑完自己挑轨道（可试听 + 看频谱）", false);
    private final JCheckBox midBox = new JCheckBox("MIDI", true);
    private final JCheckBox xmlBox = new JCheckBox("XML", true);
    private final JCheckBox abcBox = new JCheckBox("ABC", true);
    private final JCheckBox lyBox = new JCheckBox("Lily", true);
    private final JCheckBox txtBox = new JCheckBox("简谱", true);
    private final JTextField outputField = new JTextField();
    private final JButton startButton = UiKit.primaryButton("开始扒谱");
    private final JButton cancelButton = UiKit.secondaryButton("取消");
    private final JProgressBar progress = new JProgressBar();
    private final JLabel statusLabel = new JLabel("把音频拖进来，或点“添加文件”");
    private final JTextArea logArea = new JTextArea(5, 30);
    private final AtomicBoolean cancelled = new AtomicBoolean();
    /** 当前这轮的引擎；取消要打到它头上，光改标志位杀不掉 python。 */
    private volatile ScoreEngine engine;
    /** 界面上自己跑的秒表：跟引擎心跳无关，每秒刷新一次"已用时间"。 */
    private final javax.swing.Timer clock = new javax.swing.Timer(1000, event -> refreshClock());
    private long runStarted;
    /** 最近一次收到进度的时间；超过 10 分钟没动静就认为引擎卡死。 */
    private volatile long lastProgressAt;
    private String stageText = "";
    private int lastPercent = -1;
    private long percentStamp;
    private double percentPerSecond;
    private volatile boolean running;

    ScoreView(Path rootDirectory, SystemCapabilities.Toolchain tools) {
        this.rootDirectory = rootDirectory;
        this.tools = tools;
        this.setOpaque(false);
        this.setLayout(new BorderLayout(0, 18));
        this.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 0));
        this.add(buildMain(), BorderLayout.CENTER);
        this.add(buildSettings(), BorderLayout.EAST);
        // 整个板块都能接拖放（之前只有别的板块能拖，扒谱板块拖进来没反应）
        this.setTransferHandler(new DropHandler());
        fillQualities();
        // 单轨（不分声部）时默认抽主旋律：整段扒出来的多声部很难听出歌，抽一条线更容易认
        this.melodyBox.setSelected(this.stemsBox.getSelectedIndex() == 0);
    }

    // ------------------------------------------------------------------ 接口

    @Override
    public JComponent component() {
        return this;
    }

    @Override
    public boolean isRunning() {
        return this.running;
    }

    @Override
    public void setUseGpu(boolean useGpu) {
        // 扒谱的算力由引擎自己挑（有 CUDA 就用），这里不用管
    }

    /** 递归删目录，删不掉就算了。 */
    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // 删不掉就留着
                }
            });
        } catch (Exception ignored) {
            // 目录可能已经被删了
        }
    }

    Path currentOutputDirectory() {
        return outputDirectory();
    }

    @Override
    public Path outputDirectory() {
        String text = this.outputField.getText().trim();
        return text.isEmpty() ? this.rootDirectory.resolve("output") : Path.of(text);
    }

    @Override
    public void close() {
        this.cancelled.set(true);
        ScoreEngine current = this.engine;
        if (current != null) {
            current.cancel();
        }
    }

    /** 支持的扩展名，用于提示。 */
    private String supportedList() {
        return Mode.SCORE.extensions.stream().sorted()
                .collect(java.util.stream.Collectors.joining(" / "));
    }

    @Override
    public void addPaths(List<Path> paths) {
        if (this.running) {
            return;
        }
        int added = 0;
        int skipped = 0;
        for (Path path : paths) {
            if (!Files.isRegularFile(path)) {
                continue;
            }
            // 音频可以扒谱；MIDI 直接转格式（也允许进队列）
            String extension = MediaEngine.extension(path);
            boolean midi = "mid".equals(extension) || "midi".equals(extension);
            if (!midi && !Mode.SCORE.supports(extension)) {
                skipped++;
                continue;
            }
            if (this.queue.contains(path)) {
                continue;
            }
            this.queue.add(path);
            double megabytes;
            try {
                megabytes = Files.size(path) / 1024.0 / 1024.0;
            } catch (Exception exception) {
                megabytes = 0;
            }
            this.model.addRow(new Object[]{path.getFileName().toString(),
                    String.format("%.1f MB", megabytes), "等待", "0%"});
            added++;
        }
        if (added > 0) {
            this.statusLabel.setText("已加入 " + this.queue.size() + " 个文件");
        }
        if (skipped > 0) {
            String supported = this.supportedList();
            this.statusLabel.setText((added > 0 ? "已加入 " + this.queue.size() + " 个；" : "")
                    + "跳过 " + skipped + " 个不是音频的文件（支持 " + supported + "）");
            this.appendLog("跳过 " + skipped + " 个不是音频的文件，支持的格式：" + supported);
        }
    }

    /** 接住拖进来的文件/文件夹。 */
    private final class DropHandler extends javax.swing.TransferHandler {

        @Override
        public boolean canImport(TransferSupport support) {
            return support.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)
                    && !ScoreView.this.running;
        }

        @Override
        public boolean importData(TransferSupport support) {
            try {
                @SuppressWarnings("unchecked")
                List<java.io.File> files = (List<java.io.File>) support.getTransferable()
                        .getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor);
                List<Path> paths = new ArrayList<>();
                for (java.io.File file : files) {
                    if (file.isDirectory()) {
                        try (var stream = Files.list(file.toPath())) {
                            stream.filter(Files::isRegularFile)
                                    .filter(path -> Mode.SCORE.supports(MediaEngine.extension(path)))
                                    .forEach(paths::add);
                        }
                    } else {
                        paths.add(file.toPath());
                    }
                }
                ScoreView.this.addPaths(paths);
                return true;
            } catch (Exception exception) {
                return false;
            }
        }
    }

    // ------------------------------------------------------------------ 主区

    private JComponent buildMain() {
        JPanel column = new JPanel(new BorderLayout(0, 18));
        column.setOpaque(false);

        UiKit.RoundedPanel drop = new UiKit.RoundedPanel(java.awt.Color.WHITE, 22);
        drop.setLayout(new BoxLayout(drop, BoxLayout.Y_AXIS));
        drop.setBorder(BorderFactory.createEmptyBorder(24, 24, 24, 24));
        drop.setPreferredSize(new Dimension(0, 200));
        JLabel title = new JLabel("添加要扒谱的音频", JLabel.CENTER);
        title.setFont(title.getFont().deriveFont(java.awt.Font.BOLD, 19.0f));
        title.setForeground(UiKit.TEXT);
        JLabel hint = new JLabel("拖进来，或点下面的按钮选择；一首歌一条队列", JLabel.CENTER);
        hint.setForeground(UiKit.MUTED);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 0));
        buttons.setOpaque(false);
        JButton addFile = UiKit.secondaryButton("添加文件…");
        addFile.addActionListener(event -> this.choose(false));
        JButton addFolder = UiKit.secondaryButton("添加文件夹…");
        addFolder.addActionListener(event -> this.choose(true));
        buttons.add(addFile);
        buttons.add(addFolder);
        title.setAlignmentX(Component.CENTER_ALIGNMENT);
        hint.setAlignmentX(Component.CENTER_ALIGNMENT);
        buttons.setAlignmentX(Component.CENTER_ALIGNMENT);
        drop.add(Box.createVerticalStrut(6));
        drop.add(title);
        drop.add(Box.createVerticalStrut(8));
        drop.add(hint);
        drop.add(Box.createVerticalStrut(14));
        drop.add(buttons);
        drop.setTransferHandler(new DropHandler());
        column.add(drop, BorderLayout.NORTH);

        JPanel listCard = new UiKit.RoundedPanel(java.awt.Color.WHITE, 22);
        listCard.setLayout(new BorderLayout(0, 12));
        listCard.setBorder(BorderFactory.createEmptyBorder(16, 20, 16, 20));
        JPanel header = new JPanel(new BorderLayout());
        header.setOpaque(false);
        JLabel count = new JLabel("待扒谱的文件");
        count.setFont(count.getFont().deriveFont(java.awt.Font.BOLD, 15.0f));
        count.setForeground(UiKit.TEXT);
        header.add(count, BorderLayout.WEST);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.setOpaque(false);
        JButton remove = UiKit.secondaryButton("移除选中");
        remove.addActionListener(event -> this.removeSelected());
        JButton clear = UiKit.secondaryButton("清空列表");
        clear.addActionListener(event -> {
            if (!this.running) {
                this.queue.clear();
                this.model.setRowCount(0);
            }
        });
        actions.add(remove);
        actions.add(clear);
        header.add(actions, BorderLayout.EAST);
        listCard.add(header, BorderLayout.NORTH);

        this.table.setRowHeight(34);
        this.table.setFillsViewportHeight(true);
        this.table.getTableHeader().setReorderingAllowed(false);
        this.table.setFillsViewportHeight(true);
        this.table.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        int[] widths = {300, 70, 180, 80};
        for (int index = 0; index < widths.length; index++) {
            this.table.getColumnModel().getColumn(index).setPreferredWidth(widths[index]);
        }
        JScrollPane scroll = new JScrollPane(this.table);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getViewport().setBackground(java.awt.Color.WHITE);
        this.table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                // 双击看状态，不做额外事
            }
        });
        listCard.add(scroll, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout(10, 0));
        footer.setOpaque(false);
        this.progress.setStringPainted(true);
        this.progress.setPreferredSize(new Dimension(0, 10));
        this.statusLabel.setForeground(UiKit.MUTED);
        footer.add(this.statusLabel, BorderLayout.CENTER);
        listCard.add(footer, BorderLayout.SOUTH);

        column.add(listCard, BorderLayout.CENTER);
        return column;
    }

    // ------------------------------------------------------------------ 右栏

    private JComponent buildSettings() {
        UiKit.RoundedPanel card = new UiKit.RoundedPanel(java.awt.Color.WHITE, 24);
        card.setLayout(new BorderLayout(0, 12));
        card.setBorder(BorderFactory.createEmptyBorder(20, 20, 20, 20));
        card.setPreferredSize(new Dimension(326, 0));

        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.setMaximumSize(new Dimension(268, Integer.MAX_VALUE));

        JLabel title = new JLabel("扒谱设置");
        title.setFont(title.getFont().deriveFont(java.awt.Font.BOLD, 18.0f));
        title.setForeground(UiKit.TEXT);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(title);
        body.add(Box.createVerticalStrut(4));

        body.add(this.row("质量", this.qualityBox, "越高越准也越慢"));
        body.add(Box.createVerticalStrut(2));
        body.add(this.row("声部", this.stemsBox, "决定要不要分离人声/鼓/贝斯"));
        body.add(Box.createVerticalStrut(2));
        body.add(this.row("合并轨道", this.mergeBox, "超过上限时按家族合并"));
        // 四个勾选项挤成 2×2，省下三行高度
        JPanel options = new JPanel(new java.awt.GridLayout(2, 2, 4, 2));
        options.setOpaque(false);
        options.setAlignmentX(Component.LEFT_ALIGNMENT);
        options.setMaximumSize(new Dimension(268, 56));
        options.setMinimumSize(new Dimension(268, 44));
        this.vocalBox.setOpaque(false);
        this.vocalBox.setText("保留人声");
        this.vocalBox.setToolTipText("不勾则人声轨不导出（伴奏谱更干净）");
        this.vocalBox.setFont(this.vocalBox.getFont().deriveFont(11.0f));
        this.vocalAudioBox.setOpaque(false);
        this.vocalAudioBox.setText("人声 WAV");
        this.vocalAudioBox.setToolTipText("把分离出来的 vocals 轨单独存成 WAV");
        this.vocalAudioBox.setFont(this.vocalAudioBox.getFont().deriveFont(11.0f));
        this.melodyBox.setOpaque(false);
        this.melodyBox.setText("只要旋律");
        this.melodyBox.setToolTipText("只保留一条单声部旋律线，适合认歌");
        this.melodyBox.setFont(this.melodyBox.getFont().deriveFont(11.0f));
        this.advancedBox.setOpaque(false);
        this.advancedBox.setText("高级选轨");
        this.advancedBox.setToolTipText("跑完弹窗自己挑轨道，可试听、看频谱");
        this.advancedBox.setFont(this.advancedBox.getFont().deriveFont(11.0f));
        this.stemPickBox.setOpaque(false);
        this.stemPickBox.setToolTipText("勾选后立刻选乐器，跑完把选中的乐器导成无损 WAV");
        this.stemPickBox.addActionListener(event -> {
            if (!this.stemPickBox.isSelected()) {
                return;
            }
            if (this.askStems()) {
                this.appendLog("单轨导出：" + String.join(" + ", this.pickedStems)
                        + (this.mergePicked ? "（合成一份文件）" : "（每个乐器各一个文件）"));
            } else {
                this.stemPickBox.setSelected(false);
            }
        });
        this.stemPickBox.setFont(this.stemPickBox.getFont().deriveFont(11.0f));
        options.add(this.stemPickBox);
        options.add(this.vocalBox);
        options.add(this.vocalAudioBox);
        options.add(this.melodyBox);
        options.add(this.advancedBox);
        body.add(options);
        body.add(Box.createVerticalStrut(3));

        body.add(this.row("线程数", this.threadsSpinner, "CPU 线程越多越快（建议核心数的一半）"));
        body.add(Box.createVerticalStrut(4));

        JLabel formatLabel = new JLabel("导出格式");
        formatLabel.setForeground(UiKit.MUTED);
        formatLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(formatLabel);
        body.add(Box.createVerticalStrut(2));
        JPanel formats = new JPanel(new java.awt.GridLayout(2, 3, 2, 0));
        formats.setOpaque(false);
        formats.setAlignmentX(Component.LEFT_ALIGNMENT);
        formats.setMaximumSize(new Dimension(268, 40));
        formats.setMinimumSize(new Dimension(268, 32));
        this.midBox.setToolTipText("标准 MIDI（Type 1，多轨）");
        this.xmlBox.setToolTipText("MusicXML，MuseScore 等能打开");
        this.abcBox.setToolTipText("ABC 记谱（纯文本乐谱）");
        this.lyBox.setToolTipText("LilyPond 源码，可编译成漂亮 PDF");
        this.txtBox.setToolTipText("简谱文本，方便手改");
        for (JCheckBox box : new JCheckBox[]{this.midBox, this.xmlBox, this.abcBox, this.lyBox, this.txtBox}) {
            box.setOpaque(false);
            box.setFont(box.getFont().deriveFont(11.0f));
            formats.add(box);
        }
        body.add(formats);
        body.add(Box.createVerticalStrut(4));

        // 保存位置：路径框 + "…" 按钮并排，省掉标题行
        JPanel outputRow = new JPanel(new java.awt.BorderLayout(4, 0));
        outputRow.setOpaque(false);
        outputRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        outputRow.setMaximumSize(new Dimension(268, 30));
        this.outputField.setText(this.rootDirectory.resolve("output").toString());
        this.outputField.setToolTipText("扒谱导出到哪个文件夹");
        this.outputField.setPreferredSize(new Dimension(228, 28));
        this.outputField.setMaximumSize(new Dimension(228, 28));
        JButton chooseOutput = UiKit.secondaryButton("…");
        chooseOutput.setToolTipText("更改文件夹");
        chooseOutput.setPreferredSize(new Dimension(36, 28));
        chooseOutput.setMaximumSize(new Dimension(36, 28));
        chooseOutput.addActionListener(event -> this.chooseOutput());
        outputRow.add(this.outputField, java.awt.BorderLayout.CENTER);
        outputRow.add(chooseOutput, java.awt.BorderLayout.EAST);
        body.add(outputRow);
        body.add(Box.createVerticalStrut(4));

        this.statusLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        this.logArea.setEditable(false);
        this.logArea.setLineWrap(true);
        this.logArea.setWrapStyleWord(true);
        this.logArea.setFont(this.logArea.getFont().deriveFont(11.0f));
        this.logArea.setBackground(new java.awt.Color(0xF7F7FA));
        this.logArea.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        JScrollPane logScroll = new JScrollPane(this.logArea);
        logScroll.setBorder(BorderFactory.createEmptyBorder());
        logScroll.setPreferredSize(new Dimension(268, 96));
        logScroll.setMaximumSize(new Dimension(268, 240));
        logScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(logScroll);
        // 多余的高度交给这块空白，避免 BoxLayout 去挤压别的控件（以前线程数那一整行会被压没）
        body.add(Box.createVerticalGlue());

        // 内容偶尔还会比卡片高一点点：套一层透明滚动条，永远不裁切
        JScrollPane bodyScroll = new JScrollPane(body);
        bodyScroll.setBorder(BorderFactory.createEmptyBorder());
        bodyScroll.setOpaque(false);
        bodyScroll.getViewport().setOpaque(false);
        bodyScroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        bodyScroll.setPreferredSize(new Dimension(286, 0));
        bodyScroll.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        bodyScroll.getVerticalScrollBar().setUnitIncrement(16);
        bodyScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(bodyScroll, BorderLayout.CENTER);

        JPanel bottom = new JPanel();
        bottom.setOpaque(false);
        bottom.setLayout(new BoxLayout(bottom, BoxLayout.Y_AXIS));
        this.startButton.setAlignmentX(Component.CENTER_ALIGNMENT);
        this.startButton.setMaximumSize(new Dimension(268, 42));
        this.startButton.setPreferredSize(new Dimension(268, 42));
        this.startButton.addActionListener(event -> this.start());
        this.cancelButton.setAlignmentX(Component.CENTER_ALIGNMENT);
        this.cancelButton.setMaximumSize(new Dimension(268, 34));
        this.cancelButton.setVisible(false);
        this.cancelButton.addActionListener(event -> {
            this.cancelled.set(true);
            this.cancelButton.setEnabled(false);
            this.statusLabel.setText("正在取消…");
            this.appendLog("已请求取消，正在结束引擎进程…");
            ScoreEngine current = this.engine;
            if (current != null) {
                current.cancel();
            }
        });
        bottom.add(this.progress);
        bottom.add(Box.createVerticalStrut(8));
        bottom.add(this.startButton);
        bottom.add(Box.createVerticalStrut(6));
        bottom.add(this.cancelButton);
        card.add(bottom, BorderLayout.SOUTH);
        return card;
    }

    private JComponent row(String label, JComponent field, String tooltip) {
        if (field instanceof javax.swing.JComboBox<?> combo) {
            combo.putClientProperty("JComponent.sizeVariant", "small");
        }
        JPanel row = new JPanel(new BorderLayout(0, 4));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel caption = new JLabel(label);
        caption.setForeground(UiKit.MUTED);
        caption.setToolTipText(tooltip);
        row.add(caption, BorderLayout.NORTH);
        field.setPreferredSize(new Dimension(268, 32));
        field.setMinimumSize(new Dimension(180, 32));
        field.setMaximumSize(new Dimension(268, 32));
        if (field instanceof javax.swing.JComboBox<?> combo) {
            combo.setPrototypeDisplayValue(null);
        }
        field.setToolTipText(tooltip);
        row.add(field, BorderLayout.CENTER);
        row.setMaximumSize(new Dimension(268, 54));
        row.setMinimumSize(new Dimension(268, 40));
        return row;
    }

    // ------------------------------------------------------------------ 动作

    private static int defaultThreads() {
        return Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
    }

    private void choose(boolean folder) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(folder ? "选择文件夹" : "选择音频");
        chooser.setFileSelectionMode(folder ? JFileChooser.DIRECTORIES_ONLY : JFileChooser.FILES_AND_DIRECTORIES);
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            List<Path> paths = new ArrayList<>();
            for (File file : chooser.getSelectedFiles()) {
                if (file.isDirectory()) {
                    try (var stream = Files.list(file.toPath())) {
                        stream.filter(Files::isRegularFile)
                                .filter(path -> Mode.SCORE.supports(MediaEngine.extension(path)))
                                .forEach(paths::add);
                    } catch (Exception exception) {
                        this.appendLog("读取文件夹失败：" + exception.getMessage());
                    }
                } else {
                    paths.add(file.toPath());
                }
            }
            this.addPaths(paths);
        }
    }

    private void chooseOutput() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            this.outputField.setText(chooser.getSelectedFile().getAbsolutePath());
        }
    }

    private void removeSelected() {
        if (this.running) {
            return;
        }
        int[] rows = this.table.getSelectedRows();
        for (int index = rows.length - 1; index >= 0; index--) {
            this.queue.remove(rows[index]);
            this.model.removeRow(rows[index]);
        }
    }

    /**
     * 没有引擎时：找“扒谱引擎-x.y.z.7z”并用内置 7zr 解到 app\engine。
     * 找的顺序：程序目录、安装包所在目录、桌面、最后让用户自己选。
     */
    private boolean installEnginePack() {
        List<Path> candidates = new ArrayList<>();
        Path ffmpeg = this.tools.ffmpeg();
        if (ffmpeg != null && ffmpeg.getParent() != null) {
            Path appDir = ffmpeg.getParent().getParent();
            if (appDir != null) {
                candidates.add(appDir);
            }
        }
        candidates.add(this.rootDirectory);
        Path desktop = Path.of(System.getProperty("user.home", ".")).resolve("Desktop");
        candidates.add(desktop);
        Path pack = null;
        for (Path directory : candidates) {
            if (directory == null || !Files.isDirectory(directory)) {
                continue;
            }
            try (var stream = Files.list(directory)) {
                pack = stream.filter(path -> {
                            String name = path.getFileName().toString();
                            return name.startsWith("扒谱引擎") && name.endsWith(".7z");
                        })
                        .findFirst().orElse(null);
            } catch (Exception ignored) {
                // 目录不可读就算了
            }
            if (pack != null) {
                break;
            }
        }
        if (pack == null) {
            int choice = JOptionPane.showConfirmDialog(this,
                    "扒谱引擎还没装。\n\n如果下载过“扒谱引擎-2.4.0.7z”，点“是”选它，"
                            + "程序会自动解压到 app\\engine（需要约 1.5 GB）。",
                    "缺少扒谱引擎", JOptionPane.YES_NO_OPTION);
            if (choice != JOptionPane.YES_OPTION) {
                return false;
            }
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("选择扒谱引擎包（.7z）");
            chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("引擎包（.7z）", "7z"));
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
                return false;
            }
            pack = chooser.getSelectedFile().toPath();
        }
        Path sevenZip = this.tools.ffmpeg() == null ? null : this.tools.ffmpeg().getParent().resolve("7zr.exe");
        if (sevenZip == null || !Files.isRegularFile(sevenZip)) {
            this.appendLog("缺少 7zr.exe，没法解压引擎包");
            return false;
        }
        Path target = engineDirectory();
        this.appendLog("正在解压引擎包：" + pack.getFileName() + " → " + target);
        this.progress.setIndeterminate(true);
        try {
            List<String> command = List.of(sevenZip.toString(), "x", pack.toAbsolutePath().toString(),
                    "-o" + target.toAbsolutePath(), "-y");
            Process unzip = new ProcessBuilder(command).redirectErrorStream(true).start();
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(unzip.getInputStream(),
                    java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("%") || line.startsWith("Everything")) {
                        this.statusLabel.setText("解压引擎：" + line.trim());
                    }
                }
            }
            unzip.waitFor();
            this.appendLog("引擎包解压完成");
            return ScoreEngine.diagnose(target) == null;
        } catch (Exception exception) {
            this.appendLog("解压引擎包失败：" + exception.getMessage());
            return false;
        } finally {
            this.progress.setIndeterminate(false);
        }
    }

    /** 只把引擎目录里真有权重的档位放进下拉框。 */
    private void fillQualities() {
        java.util.List<ScoreEngine.Quality> list = ScoreEngine.available(engineDirectory());
        this.qualityBox.setModel(new javax.swing.DefaultComboBoxModel<>(list.toArray(new ScoreEngine.Quality[0])));
        if (list.size() == 1) {
            this.qualityBox.setToolTipText("安装包只带了 MR-MT3 权重，所以只显示这一档");
        }
    }

    /** 多选要导出的乐器；取消返回 false。 */
    private boolean askStems() {
        String[][] options = {
                {"vocals", "人声"}, {"drums", "鼓"}, {"bass", "贝斯"},
                {"guitar", "吉他（需要 6 声部模型，稍慢）"}, {"piano", "钢琴（需要 6 声部模型，稍慢）"},
                {"other", "其他"}, {"instrumental", "伴奏（人声以外的乐器混一起）"}
        };
        JPanel panel = new JPanel();
        panel.setOpaque(false);
        panel.setLayout(new javax.swing.BoxLayout(panel, javax.swing.BoxLayout.Y_AXIS));
        panel.add(new JLabel("要导出哪些乐器？（可多选）"));
        panel.add(javax.swing.Box.createVerticalStrut(6));
        java.util.List<JCheckBox> boxes = new java.util.ArrayList<>();
        for (String[] option : options) {
            JCheckBox box = new JCheckBox(option[1], this.pickedStems.contains(option[0]));
            box.setOpaque(false);
            box.putClientProperty("stem", option[0]);
            panel.add(box);
            boxes.add(box);
        }
        panel.add(javax.swing.Box.createVerticalStrut(8));
        JCheckBox mergeBox = new JCheckBox("合成一份文件（选中的乐器混在一起，只出一个）",
                this.mergePicked);
        mergeBox.setOpaque(false);
        panel.add(mergeBox);

        int choice = javax.swing.JOptionPane.showConfirmDialog(this, panel, "单独导出乐器",
                javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE);
        if (choice != javax.swing.JOptionPane.OK_OPTION) {
            return false;
        }
        this.mergePicked = mergeBox.isSelected();
        this.pickedStems.clear();
        for (JCheckBox box : boxes) {
            if (box.isSelected()) {
                this.pickedStems.add((String) box.getClientProperty("stem"));
            }
        }
        return !this.pickedStems.isEmpty();
    }

    private Path engineDirectory() {
        Path ffmpeg = this.tools.ffmpeg();
        if (ffmpeg != null && ffmpeg.getParent() != null) {
            Path tools = ffmpeg.getParent();
            Path candidate = tools.getParent() == null ? null : tools.getParent().resolve("engine");
            if (candidate != null && Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return this.rootDirectory.resolve("engine");
    }

    private void start() {
        if (this.running) {
            return;
        }
        if (this.queue.isEmpty()) {
            JOptionPane.showMessageDialog(this, "先把要扒谱的音频拖进来。", "还没有文件", JOptionPane.WARNING_MESSAGE);
            return;
        }
        String problem = ScoreEngine.diagnose(engineDirectory());
        if (problem != null && this.installEnginePack()) {
            problem = ScoreEngine.diagnose(engineDirectory());
        }
        if (problem != null) {
            JOptionPane.showMessageDialog(this,
                    "扒谱引擎不可用：" + problem + "\n\n引擎在 app\\engine 目录（便携 Python + 模型），"
                            + "完整版安装包自带；精简版需要另外装。",
                    "引擎缺失", JOptionPane.ERROR_MESSAGE);
            return;
        }
        Path output = Path.of(this.outputField.getText().trim().isEmpty()
                ? this.rootDirectory.resolve("output").toString() : this.outputField.getText().trim());
        try {
            Files.createDirectories(output);
        } catch (Exception exception) {
            JOptionPane.showMessageDialog(this, "输出目录无法创建：" + exception.getMessage(), "路径错误",
                    JOptionPane.ERROR_MESSAGE);
            return;
        }
        ScoreEngine.Quality quality = (ScoreEngine.Quality) this.qualityBox.getSelectedItem();
        int stems = switch (this.stemsBox.getSelectedIndex()) {
            case 1 -> 2;
            case 2 -> 4;
            case 3 -> 6;
            default -> 0;
        };
        int mergeTo = switch (this.mergeBox.getSelectedIndex()) {
            case 1 -> 16;
            case 2 -> 8;
            case 3 -> 4;
            default -> 0;
        };
        int threads = (Integer) this.threadsSpinner.getValue();
        boolean vocal = this.vocalBox.isSelected();
        List<String> formats = new ArrayList<>();
        if (this.midBox.isSelected()) {
            formats.add("mid");
        }
        if (this.xmlBox.isSelected()) {
            formats.add("musicxml");
        }
        if (this.abcBox.isSelected()) {
            formats.add("abc");
        }
        if (this.lyBox.isSelected()) {
            formats.add("ly");
        }
        if (this.txtBox.isSelected()) {
            formats.add("txt");
        }
        if (formats.isEmpty()) {
            JOptionPane.showMessageDialog(this, "至少选一种导出格式。", "没选格式", JOptionPane.WARNING_MESSAGE);
            return;
        }

        this.running = true;
        this.cancelled.set(false);
        this.runStarted = System.currentTimeMillis();
        this.lastProgressAt = System.currentTimeMillis();
        this.stageText = "准备中…";
        this.lastPercent = -1;
        this.percentPerSecond = 0;
        this.progress.setStringPainted(true);
        this.clock.start();
        this.logArea.setText("");
        this.startButton.setVisible(false);
        this.cancelButton.setVisible(true);
        this.progress.setValue(0);
        List<Path> files = new ArrayList<>(this.queue);
        new Thread(() -> this.runAll(files, output, quality, stems, mergeTo, threads, vocal, formats),
                "score-runner").start();
    }

    /** 秒表：只负责“已用时间”，剩余时间用实测的百分比速度算，谁快谁慢都自适应。 */
    private void refreshClock() {
        if (!this.running) {
            return;
        }
        long elapsed = System.currentTimeMillis() - this.runStarted;
        String used = "已用 " + humanDuration(elapsed);
        String rest = "";
        if (this.lastPercent > 2 && this.lastPercent < 100 && this.percentPerSecond > 0.0005) {
            long remainSeconds = Math.round((100 - this.lastPercent) / this.percentPerSecond);
            if (remainSeconds > 0 && remainSeconds < 6 * 3600) {
                rest = " · 预计还要 " + humanDuration(remainSeconds * 1000L);
            }
        }
        String text = (this.stageText.isBlank() ? "扒谱中…" : this.stageText) + " · " + used + rest;
        this.statusLabel.setText(text);
        this.progress.setString(text);
    }

    private static String humanDuration(long millis) {
        long seconds = Math.max(0, millis / 1000);
        if (seconds < 60) {
            return seconds + " 秒";
        }
        if (seconds < 3600) {
            return (seconds / 60) + " 分 " + (seconds % 60) + " 秒";
        }
        return (seconds / 3600) + " 小时 " + ((seconds % 3600) / 60) + " 分";
    }

    private void runAll(List<Path> files, Path output, ScoreEngine.Quality quality, int stems, int mergeTo,
            int threads, boolean vocal, List<String> formats) {
        int done = 0;
        int failed = 0;
        Path lastWorkDir = null;
        for (int index = 0; index < files.size(); index++) {
            if (this.cancelled.get()) {
                break;
            }
            Path source = files.get(index);
            int row = index;
            SwingUtilities.invokeLater(() -> {
                this.model.setValueAt("扒谱中…", row, 2);
                this.model.setValueAt("0%", row, 3);
            });
            Path workDir = output.resolve(safeName(source) + "_中间文件");
            lastWorkDir = workDir;
            this.appendLog("开始：" + source.getFileName());
            String sourceExtension = MediaEngine.extension(source);
            boolean midiInput = "mid".equals(sourceExtension) || "midi".equals(sourceExtension);
            if (midiInput) {
                try {
                    Score imported = Score.load(source);
                    if (this.melodyBox.isSelected()) {
                        imported = Melody.extract(imported);
                    }
                    if (this.advancedBox.isSelected()) {
                        java.util.List<Score.Part> pickedTracks = TrackPicker.pick(this, imported, null, this.tools.ffmpeg());
                        if (pickedTracks != null) {
                            Score chosen = new Score();
                            chosen.resolution = imported.resolution;
                            chosen.bpm = imported.bpm;
                            chosen.parts.addAll(pickedTracks);
                            imported = chosen;
                        }
                    }
                    String baseName = safeName(source);
                    int exported = 0;
                    for (String extension : formats) {
                        Path target = output.resolve(baseName + "." + extension);
                        ScoreExport.write(imported, target, baseName);
                        exported++;
                    }
                    this.appendLog("导入 MIDI：" + imported.nonEmpty().size() + " 轨、"
                            + imported.noteCount() + " 音，导出 " + exported + " 个文件");
                    SwingUtilities.invokeLater(() -> {
                        this.model.setValueAt("完成", row, 2);
                        this.model.setValueAt("100%", row, 3);
                    });
                    done++;
                } catch (Exception exception) {
                    failed++;
                    this.appendLog("导入失败：" + source.getFileName() + " → " + exception.getMessage());
                }
                continue;
            }
            long started = System.currentTimeMillis();
            try {
                ScoreEngine engine = new ScoreEngine(engineDirectory(), this.tools.ffmpeg());
                this.engine = engine;
                ScoreEngine.Result result = engine.run(source, workDir, quality, stems, threads, vocal,
                        (percent, message) -> {
                            SwingUtilities.invokeLater(() -> {
                                this.model.setValueAt(message, row, 2);
                                this.stageText = message;
                                this.lastProgressAt = System.currentTimeMillis();
                                if (percent < 0) {
                                    this.model.setValueAt("进行中", row, 3);
                                    if (!this.progress.isIndeterminate()) {
                                        this.progress.setIndeterminate(true);
                                    }
                                    this.progress.setString("扒谱中…");
                                } else {
                                    if (this.progress.isIndeterminate()) {
                                        this.progress.setIndeterminate(false);
                                    }
                                    long now = System.currentTimeMillis();
                                    if (this.lastPercent >= 0 && percent > this.lastPercent
                                            && now - this.percentStamp > 2000) {
                                        double delta = (percent - this.lastPercent)
                                                / Math.max(1.0, (now - this.percentStamp) / 1000.0);
                                        // 平滑一下，避免单个跳变把估算带飞
                                        this.percentPerSecond = this.percentPerSecond <= 0
                                                ? delta : this.percentPerSecond * 0.6 + delta * 0.4;
                                    }
                                    this.lastPercent = percent;
                                    this.percentStamp = now;
                                    this.progress.setValue(Math.min(100, percent));
                                    this.model.setValueAt(percent + "%", row, 3);
                                }
                            });
                        });
                engine.logLines().forEach(this::appendLog);
                // 勾了就单独导出一份纯净人声（Demucs 分离出来的 vocals 轨）
                if (this.stemPickBox.isSelected()) {
                    StemEngine stemEngine = new StemEngine(engineDirectory(), this.tools.ffmpeg());
                    if (stemEngine.ready()) {
                        List<Path> stemFiles = stemEngine.run(source, output, StemEngine.Task.PICKED, "wav",
                                List.copyOf(this.pickedStems), this.mergePicked,
                                (percent, message) -> this.appendLog("乐器 " + percent + "% " + message),
                                this::appendLog, null);
                        for (Path stemFile : stemFiles) {
                            this.appendLog("已导出：" + stemFile.getFileName());
                        }
                    } else {
                        this.appendLog("引擎缺少 separated.py，跳过单轨导出");
                    }
                }
                if (this.vocalAudioBox.isSelected()) {
                    Path vocals = result.stems() == null ? null : result.stems().get("vocals");
                    if (vocals != null && Files.isRegularFile(vocals)) {
                        Path target = output.resolve(safeName(source) + "_人声.wav");
                        Files.createDirectories(output);
                        Files.copy(vocals, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        this.appendLog("人声已导出：" + target.getFileName());
                    } else {
                        this.appendLog("没有分离出人声：声部要选 2 / 4 / 6 才会做分离");
                    }
                }
                Score score = result.toScore(mergeTo, vocal, this.melodyBox.isSelected());
                if (this.advancedBox.isSelected()) {
                    java.util.List<Score.Part> pickedTracks = TrackPicker.pick(this, score, source, this.tools.ffmpeg());
                    if (pickedTracks != null) {
                        Score chosen = new Score();
                        chosen.resolution = score.resolution;
                        chosen.bpm = score.bpm;
                        chosen.parts.addAll(pickedTracks);
                        score = chosen;
                    }
                }
                String baseName = safeName(source);
                if (formats.isEmpty()) {
                    this.appendLog("没勾任何谱面格式，只导出了人声");
                    SwingUtilities.invokeLater(() -> {
                        this.model.setValueAt("完成", row, 2);
                        this.model.setValueAt("100%", row, 3);
                    });
                    done++;
                    continue;
                }
                int exported = 0;
                for (String extension : formats) {
                    Path target = output.resolve(baseName + "." + extension);
                    ScoreExport.write(score, target, baseName);
                    exported++;
                }
                // 每轨单独一份，文件名带乐器
                Path tracks = output.resolve(baseName + "_分轨");
                Files.createDirectories(tracks);
                for (Score.Part part : score.nonEmpty()) {
                    Score one = new Score();
                    one.resolution = score.resolution;
                    one.bpm = score.bpm;
                    one.parts.add(part);
                    String name = ScoreEngine.trackFileName(part);
                    for (String extension : formats) {
                        ScoreExport.write(one, tracks.resolve(name + "." + extension), baseName + " · " + part.name);
                    }
                }
                double seconds = (System.currentTimeMillis() - started) / 1000.0;
                this.appendLog(String.format("完成：%d 条轨、%d 个音，用时 %.0f 秒，导出 %d 个文件（外加每轨 %d 份）",
                        score.nonEmpty().size(), score.noteCount(), seconds, exported, score.nonEmpty().size()));
                // 全部导出完了：把 <名字>_中间文件 删掉，输出目录只留成品
                if (!"1".equals(System.getenv("FW_KEEP_WORK"))) {
                    deleteTree(workDir);
                }
                SwingUtilities.invokeLater(() -> {
                    this.model.setValueAt("完成", row, 2);
                    this.model.setValueAt("100%", row, 3);
                });
                done++;
            } catch (Exception exception) {
                failed++;
                // 失败的这一轮不要留下 <名字>_中间文件 之类的残渣
                deleteTree(workDir);
                String message = exception.getMessage() == null ? exception.toString() : exception.getMessage();
                this.appendLog("失败：" + source.getFileName() + " → " + message);
                SwingUtilities.invokeLater(() -> {
                    this.model.setValueAt("失败：" + truncate(message, 40), row, 2);
                    this.model.setValueAt("—", row, 3);
                });
            }
        }
        if (this.cancelled.get() && lastWorkDir != null) {
            deleteTree(lastWorkDir);
        }
        int finished = done;
        int broken = failed;
        this.engine = null;
        SwingUtilities.invokeLater(() -> {
            this.running = false;
            this.clock.stop();
            this.progress.setIndeterminate(false);
            this.progress.setStringPainted(false);
            this.startButton.setVisible(true);
            this.cancelButton.setVisible(false);
            this.cancelButton.setEnabled(true);
            this.progress.setValue(this.cancelled.get() ? 0 : 100);
            if (this.cancelled.get()) {
                this.statusLabel.setText("已取消");
                this.progress.setValue(0);
                this.appendLog("已取消，引擎进程已结束");
                return;
            }
            this.statusLabel.setText("完成 " + finished + " 个" + (broken > 0 ? "，失败 " + broken + " 个" : ""));
            JOptionPane.showMessageDialog(this,
                    "完成 " + finished + " 个" + (broken > 0 ? "，失败 " + broken + " 个，看右侧日志" : "")
                            + "。\n\n输出目录：\n" + output,
                    "扒谱结束", broken > 0 ? JOptionPane.WARNING_MESSAGE : JOptionPane.INFORMATION_MESSAGE);
        });
    }

    private void appendLog(String line) {
        SwingUtilities.invokeLater(() -> {
            this.logArea.append(line + "\n");
            this.logArea.setCaretPosition(this.logArea.getDocument().getLength());
        });
    }

    private static String safeName(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private static String truncate(String text, int limit) {
        String single = text.replace('\n', ' ');
        return single.length() <= limit ? single : single.substring(0, limit) + "…";
    }
}
