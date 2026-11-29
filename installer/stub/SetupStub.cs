using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

// 格式作坊 安装器外壳：把尾巴上挂的 zip（紫色向导 + 载荷）解到临时目录，直接跑向导。
// 用户双击后看到的第一屏就是 Java 写的紫色安装向导，没有 Windows Installer 那一层。
internal static class SetupStub
{
    private const int TrailerSize = 24;
    private static readonly string LogPath = Path.Combine(Path.GetTempPath(), "format-workshop-setup.log");

    private static void Log(string message)
    {
        try
        {
            File.AppendAllText(LogPath, DateTime.Now.ToString("HH:mm:ss") + "  " + message + Environment.NewLine);
        }
        catch
        {
        }
    }
    private static readonly byte[] Magic = new byte[] { (byte)'F', (byte)'W', (byte)'S', (byte)'F', (byte)'X', (byte)'1', 0, 0 };

    [STAThread]
    private static void Main()
    {
        Application.EnableVisualStyles();
        Log("启动外壳，自身=" + Process.GetCurrentProcess().MainModule.FileName);
        string self = Process.GetCurrentProcess().MainModule.FileName;
        long zipLength = 0;
        long zipOffset = 0;
        try
        {
            using (var stream = new FileStream(self, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                if (stream.Length < TrailerSize)
                {
                    Fail("安装包不完整（文件太小）。");
                    return;
                }
                stream.Seek(-TrailerSize, SeekOrigin.End);
                var trailer = new byte[TrailerSize];
                stream.Read(trailer, 0, TrailerSize);
                for (int i = 0; i < Magic.Length; i++)
                {
                    if (trailer[i] != Magic[i])
                    {
                        Fail("安装包不完整（找不到载荷标记），可能下载中断了。");
                        return;
                    }
                }
                zipLength = BitConverter.ToInt64(trailer, 8);
                zipOffset = stream.Length - TrailerSize - zipLength;
                if (zipOffset <= 0 || zipLength <= 0)
                {
                    Fail("安装包不完整（载荷长度异常）。");
                    return;
                }
            }

            // 解压目录依次尝试：本机缓存目录 → TEMP → exe 同目录。
            // 以前直接放 exe 旁边，结果安装包放桌面时桌面上会多出一个临时文件夹，很难看。
            string workDir = null;
            string tag = Guid.NewGuid().ToString("N").Substring(0, 6);
            var candidates = new System.Collections.Generic.List<string>();
            string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (!string.IsNullOrEmpty(localAppData))
            {
                candidates.Add(Path.Combine(localAppData, "FormatWorkshopSetup_" + tag));
            }
            candidates.Add(Path.Combine(Path.GetTempPath(), "FormatWorkshopSetup_" + tag));
            candidates.Add(Path.Combine(Path.GetDirectoryName(self), "FormatWorkshopSetup_" + tag));
            foreach (string candidate in candidates)
            {
                try
                {
                    Directory.CreateDirectory(candidate);
                    string probe = Path.Combine(candidate, ".probe");
                    File.WriteAllText(probe, "ok");
                    File.Delete(probe);
                    workDir = candidate;
                    break;
                }
                catch
                {
                    // 换下一个候选目录
                }
            }
            if (workDir == null)
            {
                Fail("找不到可写的临时目录，装不了。");
                return;
            }
            Log("工作目录 " + workDir);
            Directory.CreateDirectory(workDir);
            string zipPath = Path.Combine(workDir, "setup.zip");

            using (var splash = new Splash())
            {
                splash.Show();
                splash.SetStatus("正在准备安装程序…");
                CopyPayload(self, zipPath, zipOffset, zipLength, splash);
                splash.SetStatus("正在解压安装向导…");
                Application.DoEvents();
                Log("开始解压到 " + workDir);
                ZipFile.ExtractToDirectory(zipPath, workDir);
                Log("解压完成");
                File.Delete(zipPath);
                splash.SetStatus("正在启动安装向导…");
                Application.DoEvents();
            }

            string wizard = Path.Combine(workDir, "格式作坊安装器", "格式作坊安装器.exe");
            if (!File.Exists(wizard))
            {
                var found = Directory.GetFiles(workDir, "格式作坊安装器.exe", SearchOption.AllDirectories);
                if (found.Length > 0)
                {
                    wizard = found[0];
                }
            }
            if (!File.Exists(wizard))
            {
                Fail("解压后找不到安装向导：\n" + workDir);
                return;
            }
            Log("启动向导 " + wizard);
            var process = Process.Start(new ProcessStartInfo(wizard) { WorkingDirectory = Path.GetDirectoryName(wizard) });
            Log("向导进程 " + (process == null ? "null" : process.Id.ToString()));
            try
            {
                process.WaitForExit();
                Log("向导退出，退出码 " + process.ExitCode);
            }
            finally
            {
                TryDelete(workDir);
            }
        }
        catch (Exception error)
        {
            Log("异常：" + error);
            Fail("安装程序启动失败：\n" + error.Message);
        }
    }

    private static void CopyPayload(string self, string zipPath, long offset, long length, Splash splash)
    {
        const int bufferSize = 1024 * 1024;
        var buffer = new byte[bufferSize];
        using (var source = new FileStream(self, FileMode.Open, FileAccess.Read, FileShare.Read))
        using (var target = new FileStream(zipPath, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            source.Seek(offset, SeekOrigin.Begin);
            long remaining = length;
            long done = 0;
            while (remaining > 0)
            {
                int want = (int)Math.Min(bufferSize, remaining);
                int read = source.Read(buffer, 0, want);
                if (read <= 0)
                {
                    break;
                }
                target.Write(buffer, 0, read);
                done += read;
                remaining -= read;
                splash.SetProgress((int)(done * 100 / length));
                Application.DoEvents();
            }
        }
    }

    private static void TryDelete(string dir)
    {
        try
        {
            // 向导退出后自己那份临时目录也要清掉，稍等一下让文件句柄释放
            for (int attempt = 0; attempt < 5; attempt++)
            {
                try
                {
                    Directory.Delete(dir, true);
                    return;
                }
                catch (IOException)
                {
                    Thread.Sleep(400);
                }
                catch (UnauthorizedAccessException)
                {
                    Thread.Sleep(400);
                }
            }
        }
        catch
        {
            // 删不掉就算了，临时目录会被系统清理
        }
    }

    private static void Fail(string message)
    {
        MessageBox.Show(message, "格式作坊 安装程序", MessageBoxButtons.OK, MessageBoxIcon.Error);
    }

    /// 解压时的小紫色进度窗，和主界面同一套配色。 */
    private sealed class Splash : Form
    {
        private readonly Label status = new Label();
        private readonly ProgressBar bar = new ProgressBar();

        internal Splash()
        {
            Text = "格式作坊 安装程序";
            SetStyle(ControlStyles.OptimizedDoubleBuffer | ControlStyles.AllPaintingInWmPaint
                | ControlStyles.UserPaint, true);
            DoubleBuffered = true;
            try
            {
                Icon = Icon.ExtractAssociatedIcon(Process.GetCurrentProcess().MainModule.FileName);
            }
            catch
            {
            }
            FormBorderStyle = FormBorderStyle.None;
            StartPosition = FormStartPosition.CenterScreen;
            ClientSize = new Size(480, 170);
            BackColor = Color.FromArgb(109, 40, 217);
            var title = new Label();
            title.Text = "格式作坊";
            title.ForeColor = Color.White;
            title.Font = new Font("Microsoft YaHei UI", 22f, FontStyle.Bold);
            title.AutoSize = true;
            title.Location = new Point(32, 26);
            var version = new Label();
            version.Text = "版本 2.4.0 · 正在准备安装程序";
            version.ForeColor = Color.FromArgb(221, 214, 254);
            version.Font = new Font("Microsoft YaHei UI", 9.5f);
            version.AutoSize = true;
            version.Location = new Point(34, 72);
            status.ForeColor = Color.FromArgb(237, 233, 254);
            status.Font = new Font("Microsoft YaHei UI", 9f);
            status.AutoSize = false;
            status.Location = new Point(34, 104);
            status.Size = new Size(412, 20);
            bar.Location = new Point(34, 128);
            bar.Size = new Size(412, 8);
            bar.Style = ProgressBarStyle.Continuous;
            Controls.Add(title);
            Controls.Add(version);
            Controls.Add(status);
            Controls.Add(bar);
            var border = new Panel();
            border.Dock = DockStyle.Fill;
            border.BackColor = Color.FromArgb(109, 40, 217);
            border.Paint += (sender, args) =>
            {
                using (var pen = new Pen(Color.FromArgb(167, 139, 250), 1))
                {
                    args.Graphics.DrawRectangle(pen, 0, 0, ClientSize.Width - 1, ClientSize.Height - 1);
                }
            };
            Controls.Add(border);
            border.SendToBack();
            Refresh();
        }

        internal void SetStatus(string text)
        {
            status.Text = text;
            Refresh();
        }

        internal void SetProgress(int percent)
        {
            if (percent < 0)
            {
                percent = 0;
            }
            if (percent > 100)
            {
                percent = 100;
            }
            bar.Value = percent;
        }
    }
}
