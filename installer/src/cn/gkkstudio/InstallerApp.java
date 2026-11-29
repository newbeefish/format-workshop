package cn.gkkstudio;

import com.formdev.flatlaf.themes.FlatMacLightLaf;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/**
 * 格式作坊安装器：单文件 exe 里跑起来的紫色向导。
 *
 * <p>打包时 jpackage 会把 {@code payload.7z}（整个程序 + 扒谱引擎）和 {@code 7zr.exe}
 * 一起放进 app 目录；这里负责选目录、解包、建快捷方式、写注册表、生成卸载脚本。
 */
public final class InstallerApp {

    private static final String APP_NAME = "格式作坊";
    private static final String APP_VERSION = "2.4.0";
    private static final String UNINSTALL_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\FormatWorkshop";

    private final JFrame frame = new JFrame(APP_NAME + " 安装程序");
    private final JTextField pathField = new JTextField();
    private final JCheckBox desktopBox = new JCheckBox("创建桌面快捷方式", true);
    private final JCheckBox startMenuBox = new JCheckBox("创建开始菜单项", true);
    private final JCheckBox shellBox = new JCheckBox("加上右键菜单「用 格式作坊 转换」", true);
    private final JCheckBox launchBox = new JCheckBox("装完就打开", true);
    private final JLabel statusLabel = new JLabel("准备好后点“开始安装”");
    private final JProgressBar progress = new JProgressBar();
    private final JButton installButton = new JButton("开始安装");
    private final StringBuilder shellOutput = new StringBuilder();
    private final List<String> warnings = new ArrayList<>();
    private final JButton cancelButton = new JButton("取消");
    private volatile boolean busy;
    private volatile Process extractProcess;
    private Path installDir;

    InstallerApp() {
        this.installDir = defaultInstallDir();
        this.pathField.setText(this.installDir.toString());
    }

    // ------------------------------------------------------------------ 入口

    public static void main(String[] args) {
        // 卸载模式：安装时会把本程序复制到安装目录，注册表指向它
        if (args.length > 0 && "--uninstall".equals(args[0])) {
            uninstall(args.length > 1 ? Path.of(args[1]) : defaultInstallDir());
            return;
        }
        if (args.length > 0 && "--extract-only".equals(args[0])) {
            System.out.println(payloadPath());
            return;
        }
        // 有些机器上 FlatMac 主题（macOS 风格）在这种精简运行时里会画花，换成普通的 FlatLight，
        // 并且显式指定字体，避免落到没有中文字形的字体上出现方块乱码。
        javax.imageio.ImageIO.setUseCache(false);
        java.awt.Font base = uiFont(14f);
        UIManager.put("defaultFont", base);
        try {
            com.formdev.flatlaf.FlatLightLaf.setup();
        } catch (Exception ignored) {
            // 主题起不来也要能装
        }
        UIManager.put("defaultFont", base);
        for (String key : new String[]{"Label.font", "Button.font", "CheckBox.font", "TextField.font",
                "ComboBox.font", "ProgressBar.font", "OptionPane.messageFont", "OptionPane.buttonFont"}) {
            UIManager.put(key, base);
        }
        UIManager.put("Button.arc", 18);
        UIManager.put("Component.arc", 14);
        UIManager.put("TextComponent.arc", 12);
        UIManager.put("Component.focusWidth", 1);
        UIManager.put("ScrollBar.showButtons", false);
        SwingUtilities.invokeLater(() -> new InstallerApp().show());
    }

    private static Font uiFont(float size) {
        for (String name : new String[]{"Microsoft YaHei UI", "Microsoft YaHei", "SimHei", "Dialog"}) {
            Font font = new Font(name, Font.PLAIN, Math.round(size));
            if (font.canDisplay('格')) {
                return font.deriveFont(size);
            }
        }
        return new Font(Font.DIALOG, Font.PLAIN, Math.round(size));
    }

    private static Path defaultInstallDir() {
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.isBlank()) {
            local = System.getProperty("user.home", ".");
        }
        return Path.of(local).resolve("Programs").resolve(APP_NAME);
    }

    // ------------------------------------------------------------------ 界面

    private void show() {
        this.frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        this.frame.setSize(760, 560);
        this.frame.setLocationRelativeTo(null);
        this.frame.setContentPane(buildRoot());
        setWindowIcon();
        this.frame.setLocationRelativeTo(null);
        this.frame.setVisible(true);
        this.frame.toFront();
        this.frame.requestFocus();
        this.frame.revalidate();
        this.frame.repaint();
    }

    /** 任务栏别显示 Java 那个茶杯图标。 */
    private void setWindowIcon() {
        try (var stream = InstallerApp.class.getResourceAsStream("/cn/gkkstudio/installer-icon.png")) {
            if (stream != null) {
                java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(stream);
                if (image != null) {
                    this.frame.setIconImage(image);
                }
            }
        } catch (Exception exception) {
            System.err.println("设置窗口图标失败：" + exception.getMessage());
        }
    }

    private JComponent buildRoot() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(new Color(0xF7F4FF));
        root.add(buildHero(), BorderLayout.NORTH);
        root.add(buildBody(), BorderLayout.CENTER);
        root.add(buildFooter(), BorderLayout.SOUTH);
        return root;
    }

    /** 顶部紫色大标题区。 */
    private JComponent buildHero() {
        JPanel hero = new JPanel(new BorderLayout());
        hero.setBackground(new Color(0x6D28D9));
        hero.setBorder(BorderFactory.createEmptyBorder(26, 32, 26, 32));

        JPanel texts = new JPanel();
        texts.setOpaque(false);
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        JLabel title = new JLabel(APP_NAME);
        title.setForeground(Color.WHITE);
        title.setFont(uiFont(30f).deriveFont(Font.BOLD, 30f));
        JLabel subtitle = new JLabel("图片 / 视频 / 音频 / 杂项 / 扒谱 · 版本 " + APP_VERSION);
        subtitle.setForeground(new Color(0xDDD6FE));
        subtitle.setFont(uiFont(13.5f));
        JLabel hint = new JLabel("纯本地运行 · 不联网 · 自带运行时，不用装 Java");
        hint.setForeground(new Color(0xC4B5FD));
        hint.setFont(uiFont(12.5f));
        texts.add(title);
        texts.add(Box.createVerticalStrut(6));
        texts.add(subtitle);
        texts.add(Box.createVerticalStrut(4));
        texts.add(hint);

        JPanel logo = new JPanel() {
            @Override
            protected void paintComponent(Graphics graphics) {
                Graphics2D g = (Graphics2D) graphics.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(new Color(255, 255, 255, 40));
                g.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 22, 22);
                g.setColor(Color.WHITE);
                g.setStroke(new java.awt.BasicStroke(4f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
                int w = getWidth();
                int h = getHeight();
                g.drawLine(w / 4, h / 3, w / 4, h * 2 / 3);
                g.drawLine(w / 4, h * 2 / 3, w * 3 / 4, h * 2 / 3);
                g.drawLine(w * 3 / 4, h / 3, w * 3 / 4, h * 2 / 3);
                g.drawLine(w / 3, h / 3, w * 2 / 3, h / 3);
                g.dispose();
            }
        };
        logo.setOpaque(false);
        logo.setPreferredSize(new Dimension(64, 64));
        hero.add(texts, BorderLayout.CENTER);
        hero.add(logo, BorderLayout.EAST);
        return hero;
    }

    private JComponent buildBody() {
        JPanel body = new JPanel();
        body.setOpaque(false);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBorder(BorderFactory.createEmptyBorder(22, 32, 10, 32));

        body.add(this.label("安装到"));
        body.add(Box.createVerticalStrut(6));
        JPanel pathRow = new JPanel(new BorderLayout(8, 0));
        pathRow.setOpaque(false);
        pathRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        pathRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        this.pathField.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        pathRow.add(this.pathField, BorderLayout.CENTER);
        JButton browse = new JButton("更改…");
        browse.setPreferredSize(new Dimension(88, 38));
        browse.addActionListener(event -> this.chooseDirectory());
        pathRow.add(browse, BorderLayout.EAST);
        body.add(pathRow);
        body.add(Box.createVerticalStrut(16));

        for (JCheckBox box : new JCheckBox[]{this.desktopBox, this.startMenuBox, this.shellBox, this.launchBox}) {
            box.setOpaque(false);
            box.setAlignmentX(Component.LEFT_ALIGNMENT);
            box.setFont(uiFont(13f));
            body.add(box);
            body.add(Box.createVerticalStrut(6));
        }
        body.add(Box.createVerticalStrut(10));
        body.add(this.label("会安装的内容"));
        body.add(Box.createVerticalStrut(6));
        JLabel contents = new JLabel("<html>主程序（自带裁剪运行时）· FFmpeg 内核 · 解密工具 · 扒谱引擎（便携 Python + PyTorch + 模型）<br>"
                + "全部离线可用，安装后约占用 1.8 GB。</html>");
        contents.setForeground(new Color(0x6B7280));
        contents.setFont(uiFont(12.5f));
        contents.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(contents);
        body.add(Box.createVerticalGlue());
        return body;
    }

    private JComponent buildFooter() {
        JPanel footer = new JPanel(new BorderLayout(12, 0));
        footer.setOpaque(false);
        footer.setBorder(BorderFactory.createEmptyBorder(6, 32, 22, 32));
        this.statusLabel.setForeground(new Color(0x6B7280));
        this.statusLabel.setFont(uiFont(12.5f));
        this.progress.setStringPainted(true);
        this.progress.setVisible(false);
        JPanel left = new JPanel();
        left.setOpaque(false);
        left.setLayout(new BoxLayout(left, BoxLayout.Y_AXIS));
        left.add(this.statusLabel);
        left.add(Box.createVerticalStrut(8));
        this.progress.setMaximumSize(new Dimension(Integer.MAX_VALUE, 12));
        this.progress.setPreferredSize(new Dimension(360, 12));
        left.add(this.progress);
        footer.add(left, BorderLayout.CENTER);

        JPanel buttons = new JPanel();
        buttons.setOpaque(false);
        this.cancelButton.setPreferredSize(new Dimension(96, 40));
        this.cancelButton.addActionListener(event -> {
            if (this.busy) {
                Process current = this.extractProcess;
                if (current != null) {
                    current.destroyForcibly();
                }
                this.statusLabel.setText("已取消");
            } else {
                System.exit(0);
            }
        });
        this.installButton.setPreferredSize(new Dimension(150, 40));
        this.installButton.setBackground(new Color(0x7C3AED));
        this.installButton.setForeground(Color.WHITE);
        this.installButton.setFont(uiFont(14f).deriveFont(Font.BOLD, 14f));
        this.installButton.addActionListener(event -> this.startInstall());
        buttons.add(this.cancelButton);
        buttons.add(Box.createHorizontalStrut(8));
        buttons.add(this.installButton);
        footer.add(buttons, BorderLayout.EAST);
        return footer;
    }

    private JLabel label(String text) {
        JLabel label = new JLabel(text);
        label.setFont(uiFont(13f).deriveFont(Font.BOLD, 13f));
        label.setForeground(new Color(0x374151));
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }

    private void chooseDirectory() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("选择安装位置");
        if (chooser.showOpenDialog(this.frame) == JFileChooser.APPROVE_OPTION) {
            this.pathField.setText(chooser.getSelectedFile().toPath().resolve(APP_NAME).toString());
        }
    }

    // ------------------------------------------------------------------ 安装

    private void startInstall() {
        if (this.busy) {
            return;
        }
        Path target = Path.of(this.pathField.getText().trim());
        Path payload = payloadPath();
        if (payload == null) {
            JOptionPane.showMessageDialog(this.frame, "安装包里找不到 payload.7z，这个 exe 可能不完整。",
                    "安装包损坏", JOptionPane.ERROR_MESSAGE);
            return;
        }
        Path sevenZip = payload.getParent().resolve("7zr.exe");
        if (!Files.isRegularFile(sevenZip)) {
            JOptionPane.showMessageDialog(this.frame, "安装包里找不到 7zr.exe。", "安装包损坏",
                    JOptionPane.ERROR_MESSAGE);
            return;
        }
        this.busy = true;
        this.installButton.setEnabled(false);
        this.cancelButton.setText("停止");
        this.progress.setVisible(true);
        this.progress.setIndeterminate(true);
        this.statusLabel.setText("正在解包到 " + target + "（约 1.8 GB，几分钟）…");
        new Thread(() -> this.install(target, payload, sevenZip), "installer-worker").start();
    }

    private void install(Path target, Path payload, Path sevenZip) {
        StringBuilder log = new StringBuilder();
        try {
            Files.createDirectories(target);
            stopRunningApp();
            // 1) 解包（payload 里是两个目录：格式作坊 / engine）
            List<String> command = new ArrayList<>(List.of(sevenZip.toString(), "x", payload.toString(),
                    "-o" + target, "-y", "-aoa", "-bsp1"));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            this.extractProcess = process;
            // 7zr 的 -bsp1 进度是用退格刷新同一行的（没有换行），
            // 用 readLine 只能等到最后才拿到，所以这里按字符流扫 “数字%”。
            StringBuilder digits = new StringBuilder();
            char[] chunk = new char[4096];
            int read;
            int lastPercent = -1;
            try (var stream = process.getInputStream();
                    var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                while ((read = reader.read(chunk)) > 0) {
                    log.append(chunk, 0, read);
                    for (int index = 0; index < read; index++) {
                        char current = chunk[index];
                        if (current >= '0' && current <= '9') {
                            digits.append(current);
                        } else if (current == '%') {
                            if (digits.length() > 0) {
                                int value = Math.min(99, Integer.parseInt(digits.toString()));
                                digits.setLength(0);
                                if (value != lastPercent) {
                                    lastPercent = value;
                                    SwingUtilities.invokeLater(() -> {
                                        this.progress.setIndeterminate(false);
                                        this.progress.setValue(value);
                                        this.statusLabel.setText("解包中… " + value + "%");
                                    });
                                }
                            }
                        } else {
                            digits.setLength(0);
                        }
                    }
                }
            }
            if (process.waitFor() != 0) {
                throw new IllegalStateException("解包失败（7zr 退出码 " + process.exitValue() + "）");
            }
            SwingUtilities.invokeLater(() -> {
                this.progress.setIndeterminate(true);
                this.statusLabel.setText("正在整理文件…");
            });
            // payload 直接就是最终结构（app\ / runtime\ / 格式作坊.exe），不用再挪文件了。
            // 老版本的包如果还带着外层目录，这里做个兼容。
            Path appInner = target.resolve("格式作坊");
            if (Files.isDirectory(appInner) && !Files.exists(target.resolve("格式作坊.exe"))) {
                for (Path child : Files.list(appInner).toList()) {
                    Path destination = target.resolve(child.getFileName().toString());
                    if (Files.exists(destination)) {
                        deleteRecursively(destination);
                    }
                    Files.move(child, destination);
                }
                deleteRecursively(appInner);
            }
            Path engineSource = target.resolve("engine");
            Path engineTarget = target.resolve("app").resolve("engine");
            if (Files.isDirectory(engineSource) && !Files.isDirectory(engineTarget)) {
                Files.createDirectories(engineTarget.getParent());
                Files.move(engineSource, engineTarget);
            }
            if (!Files.exists(target.resolve("格式作坊.exe"))) {
                throw new IllegalStateException("解包后没找到 格式作坊.exe，安装目录：" + target);
            }
            // 3) 把本程序也复制进去，供卸载使用
            Path self = selfExe();
            if (self != null) {
                Files.copy(self, target.resolve("卸载 格式作坊.exe"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            SwingUtilities.invokeLater(() -> this.statusLabel.setText("正在创建快捷方式和注册表项…"));
            // 4) 快捷方式 + 注册表 + 卸载信息
            createShortcuts(target);
            writeRegistry(target);
            Files.writeString(target.resolve("安装信息.txt"),
                    "格式作坊 " + APP_VERSION + "\n安装位置：" + target + "\n安装时间：" + java.time.LocalDateTime.now()
                            + "\n\n卸载：开始菜单里“卸载 格式作坊”，或运行本目录的“卸载 格式作坊.exe”。\n",
                    StandardCharsets.UTF_8);
            SwingUtilities.invokeLater(() -> {
                this.progress.setIndeterminate(false);
                this.progress.setValue(100);
                this.statusLabel.setText("安装完成");
            });
            SwingUtilities.invokeLater(() -> this.finish(target));
        } catch (Exception exception) {
            String message = exception.getMessage() == null ? exception.toString() : exception.getMessage();
            SwingUtilities.invokeLater(() -> {
                this.busy = false;
                this.installButton.setEnabled(true);
                this.cancelButton.setText("取消");
                this.progress.setIndeterminate(false);
                this.statusLabel.setText("安装失败：" + message);
                JOptionPane.showMessageDialog(this.frame, "安装失败：\n" + message + "\n\n详细日志：\n"
                        + tail(log.toString(), 800), "安装失败", JOptionPane.ERROR_MESSAGE);
            });
        }
    }

    /** 装完后把自己那份安装器副本清掉（它只是临时载体，600MB 留着太浪费）。 */
    private void cleanupSelf() {
        try {
            Path self = selfExe();
            if (self == null) {
                return;
            }
            Path root = self.getParent();
            Path script = Files.createTempFile("format-workshop-cleanup-", ".ps1");
            Files.writeString(script, "Start-Sleep -Seconds 2\r\n"
                    + "Remove-Item -Recurse -Force -ErrorAction SilentlyContinue '" + root + "'\r\n"
                    + "Remove-Item -Force -ErrorAction SilentlyContinue '" + script + "'\r\n",
                    StandardCharsets.UTF_8);
            new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle",
                    "Hidden", "-File", script.toString()).start();
        } catch (Exception exception) {
            System.err.println("清理安装器副本失败：" + exception.getMessage());
        }
    }

    /** 覆盖安装时程序可能正开着，先请它退出，否则文件被占用会移动/覆盖失败。 */
    private void stopRunningApp() {
        try {
            new ProcessBuilder("taskkill", "/f", "/im", "格式作坊.exe").redirectErrorStream(true)
                    .start().waitFor();
        } catch (Exception exception) {
            System.err.println("结束旧进程失败：" + exception.getMessage());
        }
    }

    private void finish(Path target) {
        this.busy = false;
        this.cleanupSelf();
        if (this.launchBox.isSelected()) {
            // 勾了“装完就打开”就直接开，不再弹窗问
            launchApp(target);
        } else {
            String extra = this.warnings.isEmpty() ? ""
                    : "\n\n有几件事没做成：\n  · " + String.join("\n  · ", this.warnings);
            JOptionPane.showMessageDialog(this.frame,
                    "安装完成！\n\n装到了：" + target + extra, "完成", JOptionPane.INFORMATION_MESSAGE);
        }
        this.frame.dispose();
        System.exit(0);
    }

    private void launchApp(Path target) {
        try {
            new ProcessBuilder(target.resolve(APP_NAME + ".exe").toString()).start();
        } catch (Exception exception) {
            JOptionPane.showMessageDialog(this.frame, "启动失败：" + exception.getMessage(), "启动失败",
                    JOptionPane.WARNING_MESSAGE);
        }
    }

    // ------------------------------------------------------------------ 快捷方式 / 注册表

    /** 建快捷方式；每条命令单独一行，路径一律 -LiteralPath，避免 * 和空格被当通配符/参数。 */
    private void createShortcuts(Path target) {
        Path exe = target.resolve(APP_NAME + ".exe");
        Path uninstaller = target.resolve("卸载 格式作坊.exe");
        List<String> script = new ArrayList<>();
        script.add("$ErrorActionPreference = 'Continue'");
        script.add("$ws = New-Object -ComObject WScript.Shell");
        if (this.desktopBox.isSelected()) {
            String desktop = System.getProperty("user.home") + "\\Desktop\\" + APP_NAME + ".lnk";
            script.add("$s = $ws.CreateShortcut('" + desktop + "')");
            script.add("$s.TargetPath = '" + exe + "'");
            script.add("$s.WorkingDirectory = '" + target + "'");
            script.add("$s.IconLocation = '" + exe + "'");
            script.add("$s.Save()");
        }
        if (this.startMenuBox.isSelected()) {
            String folder = System.getenv("APPDATA") + "\\Microsoft\\Windows\\Start Menu\\Programs\\" + APP_NAME;
            script.add("New-Item -ItemType Directory -Force -Path '" + folder + "' | Out-Null");
            script.add("$s = $ws.CreateShortcut('" + folder + "\\" + APP_NAME + ".lnk')");
            script.add("$s.TargetPath = '" + exe + "'");
            script.add("$s.WorkingDirectory = '" + target + "'");
            script.add("$s.Save()");
            script.add("$s = $ws.CreateShortcut('" + folder + "\\卸载 " + APP_NAME + ".lnk')");
            script.add("$s.TargetPath = '" + uninstaller + "'");
            script.add("$s.Arguments = '--uninstall \"" + target + "\"'");
            script.add("$s.Save()");
        }
        String output = runPowerShell(script);
        this.shellOutput.append(output).append('\n');
        // 右键菜单用 reg.exe，PowerShell 处理 HKCU:\...\*\... 这种路径会当成通配符报错
        if (this.shellBox.isSelected()) {
            String key = "HKCU\\Software\\Classes\\*\\shell\\FormatWorkshop";
            String[] commands = {
                    "reg add \"" + key + "\" /ve /d \"用 " + APP_NAME + " 转换\" /f",
                    "reg add \"" + key + "\" /v Icon /d \"" + exe + "\" /f",
                    "reg add \"" + key + "\\command\" /ve /d \"\\\"" + exe + "\\\" \\\"%1\\\"\" /f"};
            for (String command : commands) {
                try {
                    Process process = new ProcessBuilder("cmd.exe", "/c", command)
                            .redirectErrorStream(true).start();
                    process.waitFor();
                } catch (Exception exception) {
                    this.warnings.add("右键菜单写入失败：" + exception.getMessage());
                }
            }
        }
        if (this.desktopBox.isSelected()) {
            Path desktopLink = Path.of(System.getProperty("user.home"), "Desktop", APP_NAME + ".lnk");
            if (!Files.exists(desktopLink)) {
                this.warnings.add("桌面快捷方式没建成：" + desktopLink
                        + (output.isBlank() ? "" : "（" + firstLine(output) + "）"));
            }
        }
        if (this.startMenuBox.isSelected()) {
            Path menu = Path.of(System.getenv("APPDATA"), "Microsoft", "Windows", "Start Menu", "Programs",
                    APP_NAME, APP_NAME + ".lnk");
            if (!Files.exists(menu)) {
                this.warnings.add("开始菜单项没建成：" + menu
                        + (output.isBlank() ? "" : "（" + firstLine(output) + "）"));
            }
        }
    }
    private void writeRegistry(Path target) {
        Path appExe = target.resolve(APP_NAME + ".exe");
        Path uninstaller = target.resolve("卸载 格式作坊.exe");
        List<String> script = new ArrayList<>();
        script.add("$base = 'HKCU:\\" + UNINSTALL_KEY + "'");
        script.add("New-Item -Path $base -Force | Out-Null");
        script.add("Set-ItemProperty -Path $base -Name 'DisplayName' -Value '" + APP_NAME + " " + APP_VERSION + "'");
        script.add("Set-ItemProperty -Path $base -Name 'DisplayVersion' -Value '" + APP_VERSION + "'");
        script.add("Set-ItemProperty -Path $base -Name 'Publisher' -Value '" + APP_NAME + "'");
        script.add("Set-ItemProperty -Path $base -Name 'DisplayIcon' -Value '" + appExe + "'");
        script.add("Set-ItemProperty -Path $base -Name 'InstallLocation' -Value '" + target + "'");
        script.add("Set-ItemProperty -Path $base -Name 'UninstallString' -Value '\"" + uninstaller
                + "\" --uninstall \"" + target + "\"'");
        script.add("Set-ItemProperty -Path $base -Name 'NoModify' -Value 1 -Type DWord");
        script.add("Set-ItemProperty -Path $base -Name 'NoRepair' -Value 1 -Type DWord");
        script.add("Set-ItemProperty -Path $base -Name 'EstimatedSize' -Value 1900000 -Type DWord");
        script.add("New-Item -Path 'HKCU:\\Software\\格式作坊' -Force | Out-Null");
        script.add("Set-ItemProperty -Path 'HKCU:\\Software\\格式作坊' -Name 'InstallDir' -Value '" + target + "'");
        // 记住安装位置也写一份到程序目录旁边，方便卸载
        script.add("Set-Content -Path '" + target.resolve("install-path.txt") + "' -Value '" + target + "' -Encoding UTF8");
        String output = runPowerShell(script);
        this.shellOutput.append(output).append('\n');
        if (this.desktopBox.isSelected()) {
            Path desktopLink = Path.of(System.getProperty("user.home"), "Desktop", APP_NAME + ".lnk");
            if (!Files.exists(desktopLink)) {
                this.warnings.add("桌面快捷方式没建成：" + desktopLink + (output.isEmpty() ? "" : "（" + firstLine(output) + "）"));
            }
        }
        if (this.startMenuBox.isSelected()) {
            String menu = System.getenv("APPDATA") + "\\Microsoft\\Windows\\Start Menu\\Programs\\" + APP_NAME;
            if (!Files.isDirectory(Path.of(menu))) {
                this.warnings.add("开始菜单项没建成：" + menu);
            }
        }
    }

    /** 跑一段 PowerShell；必须写成带 BOM 的 UTF-8，否则 5.1 会按 ANSI 读，中文路径全乱。 */
    private String runPowerShell(List<String> lines) {
        if (lines.isEmpty()) {
            return "";
        }
        Path script = null;
        try {
            script = Files.createTempFile("format-workshop-install-", ".ps1");
            byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            byte[] body = String.join("\r\n", lines).getBytes(StandardCharsets.UTF_8);
            byte[] content = new byte[bom.length + body.length];
            System.arraycopy(bom, 0, content, 0, bom.length);
            System.arraycopy(body, 0, content, bom.length, body.length);
            Files.write(script, content);
            Process process = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                    "-File", script.toString()).redirectErrorStream(true).start();
            StringBuilder output = new StringBuilder();
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }
            process.waitFor();
            return output.toString().trim();
        } catch (Exception exception) {
            return "PowerShell 执行失败：" + exception.getMessage();
        } finally {
            if (script != null) {
                try {
                    Files.deleteIfExists(script);
                } catch (Exception ignored) {
                    // 删不掉就算了
                }
            }
        }
    }

    // ------------------------------------------------------------------ 卸载

    private static void uninstall(Path target) {
        try {
            if (!Files.isDirectory(target)) {
                target = defaultInstallDir();
            }
            int choice = JOptionPane.showConfirmDialog(null,
                    "要卸载 " + APP_NAME + " 吗？\n\n会删除：" + target + "\n（里面的输出文件如果存在也会一起删）",
                    "卸载 " + APP_NAME, JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (choice != JOptionPane.YES_OPTION) {
                return;
            }
            List<String> script = new ArrayList<>();
            script.add("$ws = New-Object -ComObject WScript.Shell");
            script.add("$desktop = [Environment]::GetFolderPath('Desktop') + '\\" + APP_NAME + ".lnk'");
            script.add("Remove-Item -Force -ErrorAction SilentlyContinue $desktop");
            script.add("$menu = [Environment]::GetFolderPath('StartMenu') + '\\Programs\\" + APP_NAME + "'");
            script.add("Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $menu");
            script.add("Remove-Item -Recurse -Force -ErrorAction SilentlyContinue 'HKCU:\\" + UNINSTALL_KEY + "'");
            script.add("Remove-Item -Recurse -Force -ErrorAction SilentlyContinue 'HKCU:\\Software\\格式作坊'");
            script.add("Remove-Item -Recurse -Force -ErrorAction SilentlyContinue 'HKCU:\\Software\\Classes\\*\\shell\\FormatWorkshop'");
            Path scriptFile = Files.createTempFile("format-workshop-uninstall-", ".ps1");
            // 自己删自己：用外部 powershell 等本进程退出后再删目标目录
            script.add("Start-Sleep -Milliseconds 1200");
            script.add("Remove-Item -Recurse -Force -ErrorAction SilentlyContinue '" + target + "'");
            Files.writeString(scriptFile, String.join("\r\n", script), StandardCharsets.UTF_8);
            new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                    scriptFile.toString()).start();
            JOptionPane.showMessageDialog(null, "已卸载。\n\n如果有个别文件正在被占用，重启后手动删掉 "
                    + target + " 即可。", "卸载完成", JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception exception) {
            JOptionPane.showMessageDialog(null, "卸载失败：" + exception.getMessage(), "卸载失败",
                    JOptionPane.ERROR_MESSAGE);
        }
        System.exit(0);
    }

    // ------------------------------------------------------------------ 工具

    /** 安装包里的载荷：和本程序在同一个 app 目录。 */
    private static Path payloadPath() {
        for (Path candidate : new Path[]{
                appDirectory().resolve("payload.7z"),
                appDirectory().getParent() == null ? null : appDirectory().getParent().resolve("payload.7z")}) {
            if (candidate != null && Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static Path appDirectory() {
        try {
            Path self = selfExe();
            if (self != null) {
                return self.getParent().resolve("app");
            }
        } catch (Exception ignored) {
            // 退回到工作目录
        }
        return Path.of(".").toAbsolutePath();
    }

    /** 当前 exe 的路径（jpackage 启动器会把 exe 路径放在 launcher 参数里）。 */
    private static Path selfExe() {
        String command = ProcessHandle.current().info().command().orElse("");
        if (command.toLowerCase().endsWith(".exe")) {
            return Path.of(command);
        }
        String[] args = System.getProperty("sun.java.command", "").split(" ");
        for (String arg : args) {
            if (arg.toLowerCase().endsWith(".exe")) {
                return Path.of(arg);
            }
        }
        String home = System.getProperty("jpackage.app-path");
        if (home != null) {
            return Path.of(home);
        }
        return null;
    }

    private static void deleteRecursively(Path path) throws Exception {
        if (!Files.exists(path)) {
            return;
        }
        try (var walk = Files.walk(path)) {
            for (Path item : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }

    private static String firstLine(String text) {
        int index = text.indexOf('\n');
        return index < 0 ? text : text.substring(0, index);
    }

    private static String tail(String text, int limit) {
        return text.length() <= limit ? text : text.substring(text.length() - limit);
    }
}
