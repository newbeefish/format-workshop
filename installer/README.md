# 自制安装器（单文件）

`格式作坊 安装包 x.y.z.exe` 是**一个文件**：双击 → 紫色小窗解压 → 紫色 Java 安装向导 → 装好程序。
没有 Windows Installer 那一层，也没有"先装一个安装器"的中间步骤。

## 为什么自己做

| 方案 | 结果 |
|---|---|
| jpackage `--type exe`（MSI + 外壳） | 载荷 570MB 能过，但要先装一个安装器，再点快捷方式才进真正的安装 → 两步 |
| 载荷 1.45GB 直接进 MSI | WiX `wix.exe` 退 103（2GB cab + 内存上限） |
| NSIS | 32 位 `makensis` 在打包机上有约 385MB mmap 上限，1.7GB 载荷直接挂 |
| Inno Setup | 静默安装卡在 UAC 上，装不进打包机 |

所以外壳自己做：**C# 写 99KB 自解压器 + Java 写安装向导**，两层都是我们的界面。

## 文件结构

```
格式作坊 安装包 2.4.0.exe
├─ setup-stub.exe        99 KB  C# 自解压外壳（图标 = format-converter.ico）
├─ installer-wizard.zip  601 MB 向导 app-image（jlink 运行时 + jar + payload.7z + 7zr.exe）
└─ 24 字节尾部           "FWSFX1" + int64 zipLength + 8 字节填充
```

外壳读自己文件末尾 24 字节，按 `zipLength` 把 zip 段拉出来解压到可用目录，跑 `格式作坊安装器.exe`，
向导退出后删掉临时目录。

## 向导做的事

1. 选安装位置（默认 `%LOCALAPPDATA%\Programs\格式作坊`）
2. `taskkill /f /im 格式作坊.exe`（覆盖安装时先请旧程序退出）
3. `7zr.exe x payload.7z -o<目录> -y -aoa -bsp1` 解包 1.7GB，进度按 `-bsp1` 的百分比实时走
4. 建快捷方式：桌面 / 开始菜单 / 卸载快捷方式（PowerShell + WScript.Shell，**脚本必须是 UTF-8 带 BOM**）
5. 写注册表：HKCU 卸载项、`Software\格式作坊\InstallDir`、右键菜单（用 `reg.exe`，因为 PS 会把 `*\shell` 里的 `*` 当通配符）
6. 勾了"装完就打开"就直接启动，不弹确认框
7. 收尾：清掉自己那份 600MB 副本

## 构建

```powershell
# 先有 payload.7z（内容 = app\ 和 runtime\ 和 格式作坊.exe，解压到目标目录就是成品）
.\installer\make-single-installer.ps1 `
    -Jdk "C:\Program Files\Microsoft\jdk-25.0.4.7-hotspot" `
    -Payload payload.7z `
    -Out "格式作坊-2.4.0-安装程序.exe"
```

脚本做六步：抠 ico 里的 256px PNG → 编安装器 jar → jpackage app-image → 压平 zip →
csc 编译 C# 外壳 → 拼接 + 尾部。需要 JDK 25、WiX 5（jpackage 用）、.NET Framework 4.8 的 csc。

## 踩过的坑（都写在代码注释里）

- `System.Drawing.Icon(ico,256,256).ToBitmap()` 对 PNG 压缩的 ico 会转出**彩色噪点** → 直接抠 ico 里的 PNG 数据段
- PowerShell 5.1 读 **无 BOM** 的 UTF-8 脚本会按 ANSI 解析 → 中文路径全乱、快捷方式建不出来
- `New-Item` **没有 `-LiteralPath`** 参数（只有 `-ItemType/-Path/-Force/-Value`）→ 用了就参数绑定失败
- PowerShell 处理 `HKCU:\Software\Classes\*\shell\...` 会把 `*` 当通配符 → 改用 `reg.exe`
- `7zr` 的进度是**退格刷新同一行**，`readLine()` 只能等到最后 → 按字符流扫 `数字%`
- 安装包放桌面时若解压到 exe 旁边，桌面会多出临时文件夹 → 依次尝试 本机缓存 / TEMP / exe 目录