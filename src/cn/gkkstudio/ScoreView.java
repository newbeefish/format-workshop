package cn.gkkstudio;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.ActionEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;

/**
 * 音乐转 MIDI 板块：内置一个小浏览器，专门搜网上的 MIDI。
 *
 * 只做一件事：
 *   输歌名 / 作者 → 搜 bitmidi → 列候选 → 选一条下载到输出目录
 *   也可以把歌曲文件拖进来，自动读标签当搜索词
 *
 * 本地转写那套（分离、pYIN、编曲骨架…）已经去掉，这里只负责"找现成的"。
 */
final class ScoreView {

    private final SystemCapabilities.Toolchain tools;
    private final Path output;
    private final JPanel card = new JPanel(new BorderLayout());
    private final JTextField searchField = new JTextField();
    private final DefaultListModel<MidiFinder.Hit> model = new DefaultListModel<>();
    private final JList<MidiFinder.Hit> resultList = new JList<>(model);
    private final JLabel hintLabel = new JLabel("输歌名或作者，比如：September 或 Earth Wind & Fire");
    private final JCheckBox useGpuBox = new JCheckBox("显卡加速", false);
    private volatile boolean running = false;
    private volatile Thread worker;

    ScoreView(Path rootDirectory, SystemCapabilities.Toolchain tools) {
        this.tools = tools;
        this.output = rootDirectory.resolve("output");
        try {
            Files.createDirectories(this.output);
        } catch (Exception ignored) {
            // 建不了就算，下载时再试
        }
        this.buildUi();
    }

    private void buildUi() {
        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBorder(BorderFactory.createEmptyBorder(22, 26, 22, 26));

        JLabel title = new JLabel("搜 MIDI");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 26f));
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(title);
        body.add(Box.createVerticalStrut(4));

        JLabel subtitle = new JLabel("网上已经有现成的编曲 MIDI，搜到直接下载，比自己转好听得多。");
        subtitle.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(subtitle);
        body.add(Box.createVerticalStrut(16));

        JPanel searchRow = new JPanel();
        searchRow.setOpaque(false);
        searchRow.setLayout(new BoxLayout(searchRow, BoxLayout.X_AXIS));
        searchRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        this.searchField.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));
        this.searchField.addActionListener(this::onSearch);
        searchRow.add(this.searchField);
        searchRow.add(Box.createHorizontalStrut(8));
        JButton searchButton = new JButton("搜索");
        searchButton.addActionListener(this::onSearch);
        searchRow.add(searchButton);
        body.add(searchRow);
        body.add(Box.createVerticalStrut(6));

        this.hintLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        this.hintLabel.setForeground(new java.awt.Color(0x77, 0x77, 0x77));
        body.add(this.hintLabel);
        body.add(Box.createVerticalStrut(10));

        this.resultList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        this.resultList.setFont(this.resultList.getFont().deriveFont(Font.PLAIN, 14f));
        JScrollPane scroll = new JScrollPane(this.resultList);
        scroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(scroll);
        body.add(Box.createVerticalStrut(10));

        JPanel buttons = new JPanel();
        buttons.setOpaque(false);
        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
        buttons.setAlignmentX(Component.LEFT_ALIGNMENT);
        JButton download = new JButton("下载选中的");
        download.addActionListener(this::onDownload);
        JButton open = new JButton("打开输出文件夹");
        open.addActionListener(this::onOpenFolder);
        buttons.add(download);
        buttons.add(Box.createHorizontalStrut(8));
        buttons.add(open);
        buttons.add(Box.createHorizontalGlue());
        body.add(buttons);

        JScrollPane page = new JScrollPane(body);
        page.setBorder(null);
        page.setOpaque(false);
        page.getViewport().setOpaque(false);
        this.card.add(page, BorderLayout.CENTER);
        // 拖放要挂在整个面板、滚动面板和内容面板上，否则鼠标在子组件上时不触发
        DropHandler drop = new DropHandler();
        this.card.setTransferHandler(drop);
        page.setTransferHandler(drop);
        body.setTransferHandler(drop);
        this.resultList.setTransferHandler(drop);
        this.searchField.setTransferHandler(drop);
    }

    // ---------- 交互 ----------

    private void onSearch(ActionEvent event) {
        String query = this.searchField.getText().trim();
        if (query.isEmpty()) {
            this.hintLabel.setText("先输点东西，比如 September");
            return;
        }
        this.search(query);
    }

    private void search(String query) {
        if (this.running) {
            return;
        }
        this.running = true;
        this.model.clear();
        this.hintLabel.setText("正在搜「" + query + "」…");
        this.worker = new Thread(() -> {
            List<MidiFinder.Hit> hits = MidiFinder.searchQuery(this.tools.ffmpeg(), query, this::log);
            SwingUtilities.invokeLater(() -> {
                for (MidiFinder.Hit hit : hits) {
                    this.model.addElement(hit);
                }
                this.hintLabel.setText(hits.isEmpty()
                        ? "没搜到。换个写法试试，比如只写歌名或只写作者。"
                        : "找到 " + hits.size() + " 条，选一条下载。");
                this.running = false;
            });
        }, "midi-search");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    private void onDownload(ActionEvent event) {
        MidiFinder.Hit selected = this.resultList.getSelectedValue();
        if (selected == null) {
            this.hintLabel.setText("先在列表里选一条。");
            return;
        }
        this.hintLabel.setText("正在下载：" + selected.title());
        String safeName = selected.title().replaceAll("[\\\\/:*?\"<>|]", "_");
        new Thread(() -> {
            Path midi = MidiFinder.download(selected, this.output,
                    Path.of(safeName + ".mid"), this::log);
            SwingUtilities.invokeLater(() -> this.hintLabel.setText(midi != null
                    ? "已保存：" + midi.getFileName()
                    : "下载失败，换一条试试。"));
        }, "midi-download").start();
    }

    private void onOpenFolder(ActionEvent event) {
        try {
            Files.createDirectories(this.output);
            Desktop.getDesktop().open(this.output.toFile());
        } catch (Exception error) {
            this.hintLabel.setText("打不开文件夹：" + error.getMessage());
        }
    }

    private void log(String message) {
        System.out.println("[搜索] " + message);
    }

    // ---------- 拖文件进来 ----------

    private final class DropHandler extends TransferHandler {
        @Override
        public boolean canImport(TransferSupport support) {
            return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
        }

        @Override
        public boolean importData(TransferSupport support) {
            if (!canImport(support)) {
                return false;
            }
            try {
                @SuppressWarnings("unchecked")
                List<java.io.File> files = (List<java.io.File>)
                        support.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
                if (files.isEmpty()) {
                    return false;
                }
                Path first = files.get(0).toPath();
                String query = MidiFinder.queryFromFile(ScoreView.this.tools.ffmpeg(), first);
                if (query.isBlank()) {
                    query = first.getFileName().toString().replaceAll("\\.[^.]+$", "");
                }
                ScoreView.this.searchField.setText(query);
                ScoreView.this.search(query);
                return true;
            } catch (Exception error) {
                return false;
            }
        }
    }

    // ---------- 对外接口 ----------

    public JComponent component() {
        return this.card;
    }

    public boolean isRunning() {
        return this.running;
    }

    public void setUseGpu(boolean useGpu) {
        this.useGpuBox.setSelected(useGpu);
    }

    public Path outputDirectory() {
        return this.output;
    }

    public Path currentOutputDirectory() {
        return this.output;
    }

    public void addPaths(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        Path first = paths.get(0);
        String query = MidiFinder.queryFromFile(this.tools.ffmpeg(), first);
        if (query.isBlank()) {
            query = first.getFileName().toString().replaceAll("\\.[^.]+$", "");
        }
        this.searchField.setText(query);
        this.search(query);
    }

    public void close() {
        Thread thread = this.worker;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
