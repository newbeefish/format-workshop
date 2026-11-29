# 打「单文件 + 自制紫色安装器」的完整流程
#
#   1. 安装器 jar   = 主 jar + InstallerApp + 图标 PNG
#   2. 向导 app-image = jlink 运行时 + 上面那个 jar + payload.7z + 7zr.exe
#   3. wizard.zip   = 把 app-image 整个压平
#   4. setup-stub.exe = csc 编译的 C# 自解压外壳（图标用 format-converter.ico）
#   5. 最终 exe      = stub + wizard.zip + 24 字节尾部（magic FWSFX1 + zip 长度）
#
# 用法： .\make-single-installer.ps1 -Jdk "C:\Program Files\Microsoft\jdk-25.0.4.7-hotspot" `
#                                    -Payload payload.7z -Out 格式作坊-2.4.0-安装程序.exe
param(
    [Parameter(Mandatory = $true)][string]$Jdk,
    [Parameter(Mandatory = $true)][string]$Payload,
    [Parameter(Mandatory = $true)][string]$Out,
    [string]$Version = "2.4.0",
    [string]$RuntimeImage = "",
    [string]$MainJar = "",
    [string]$Icon = "",
    [string]$SevenZip = ""
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
# 这个脚本可以放在 proj\installer\ 里，向上找到工作区根（含 build-fmt 的那层）
$root = $PSScriptRoot
while ($root -and -not (Test-Path (Join-Path $root 'build-fmt'))) {
    $parent = Split-Path -Parent $root
    if ($parent -eq $root -or -not $parent) { break }
    $root = $parent
}
if (-not (Test-Path (Join-Path $root 'build-fmt'))) { throw "找不到工作区根目录（应包含 build-fmt）" }
if (-not $RuntimeImage) { $RuntimeImage = Join-Path $root 'build-fmt\runtime-232' }
if (-not $MainJar) { $MainJar = Join-Path $root 'FormatWorkshop.jar' }
if (-not $Icon) { $Icon = Join-Path $root 'format-converter.ico' }
if (-not $SevenZip) { $SevenZip = Join-Path $root '7zr.exe' }

$work = Join-Path $root 'build-fmt'
$installerSrc = Join-Path $root 'proj\installer\cn\gkkstudio\InstallerApp.java'
$stubSrc = Join-Path $root 'proj\installer\stub\SetupStub.cs'
$classes = Join-Path $work 'installer-classes'
$stage = Join-Path $work 'installer-in'
$appImage = Join-Path $work 'installer-image'
$zipPath = Join-Path $work 'installer-wizard.zip'
$stub = Join-Path $work 'setup-stub.exe'
$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'

foreach ($path in @($Jdk, $Payload, $RuntimeImage, $MainJar, $Icon, $SevenZip, $installerSrc, $stubSrc)) {
    if (-not (Test-Path $path)) { throw "找不到：$path" }
}
if (-not (Test-Path $csc)) { throw "找不到 C# 编译器：$csc" }

# ------------------------------------------------------------------ 1. 图标 PNG
# ICO 里的 256x256 通常本身就是 PNG，直接抠数据段 —— 用 System.Drawing 转会把透明图转成噪点
Write-Host "[1/6] 从 ico 里抠出 256x256 PNG"
$icoBytes = [System.IO.File]::ReadAllBytes($Icon)
$count = [BitConverter]::ToUInt16($icoBytes, 4)
$png = $null
for ($i = 0; $i -lt $count; $i++) {
    $offset = 6 + $i * 16
    $width = if ($icoBytes[$offset] -eq 0) { 256 } else { $icoBytes[$offset] }
    if ($width -eq 256) {
        $size = [BitConverter]::ToUInt32($icoBytes, $offset + 8)
        $start = [BitConverter]::ToUInt32($icoBytes, $offset + 12)
        $candidate = New-Object byte[] $size
        [Array]::Copy($icoBytes, $start, $candidate, 0, $size)
        if ($candidate[0] -eq 0x89 -and $candidate[1] -eq 0x50) { $png = $candidate }
    }
}
if (-not $png) { throw "ico 里没有 256x256 的 PNG 条目" }
$iconPng = Join-Path $work 'installer-icon.png'
[System.IO.File]::WriteAllBytes($iconPng, $png)

# ------------------------------------------------------------------ 2. 安装器 jar
Write-Host "[2/6] 编译安装器并打 jar"
Remove-Item -Recurse -Force $classes -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $classes | Out-Null
& (Join-Path $Jdk 'bin\javac.exe') -encoding UTF-8 -nowarn -cp $MainJar -d $classes $installerSrc
if ($LASTEXITCODE -ne 0) { throw "安装器编译失败" }
New-Item -ItemType Directory -Force (Join-Path $classes 'cn\gkkstudio') | Out-Null
Copy-Item $iconPng (Join-Path $classes 'cn\gkkstudio\installer-icon.png') -Force
$installerJar = Join-Path $work 'FormatWorkshop-Setup.jar'
Copy-Item $MainJar $installerJar -Force
& (Join-Path $Jdk 'bin\jar.exe') uf $installerJar -C $classes cn
if ($LASTEXITCODE -ne 0) { throw "jar 打包失败" }

# ------------------------------------------------------------------ 3. 向导 app-image
Write-Host "[3/6] 生成安装向导 app-image"
Remove-Item -Recurse -Force $stage, $appImage -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $stage, $appImage | Out-Null
Copy-Item $installerJar (Join-Path $stage 'FormatWorkshop-Setup.jar') -Force
Copy-Item $Payload (Join-Path $stage 'payload.7z') -Force
Copy-Item $SevenZip (Join-Path $stage '7zr.exe') -Force
& (Join-Path $Jdk 'bin\jpackage.exe') --type app-image --name "格式作坊安装器" `
    --app-version $Version --vendor "格式作坊" --input $stage `
    --main-jar 'FormatWorkshop-Setup.jar' --main-class 'cn.gkkstudio.InstallerApp' `
    --icon $Icon --runtime-image $RuntimeImage `
    --java-options '-Dsun.java2d.d3d=false' --java-options '-Dsun.java2d.opengl=false' `
    --java-options '-Dsun.java2d.noddraw=true' --java-options '-Dfile.encoding=UTF-8' `
    --dest $appImage --temp (Join-Path $work ('jpkg-' + (Get-Date -Format 'HHmmss')))
if ($LASTEXITCODE -ne 0) { throw "jpackage app-image 失败" }

# ------------------------------------------------------------------ 4. 压平 zip
Write-Host "[4/6] 打包 zip"
Remove-Item -Force $zipPath -ErrorAction SilentlyContinue
Push-Location $appImage
& (Join-Path $Jdk 'bin\jar.exe') --create --file $zipPath --no-manifest -C . '格式作坊安装器'
if ($LASTEXITCODE -ne 0) { Pop-Location; throw "zip 打包失败" }
Pop-Location

# ------------------------------------------------------------------ 5. C# 外壳
Write-Host "[5/6] 编译自解压外壳"
& $csc /nologo /target:winexe /optimize+ /platform:anycpu "/win32icon:$Icon" `
    /r:System.dll /r:System.Drawing.dll /r:System.Windows.Forms.dll `
    /r:System.IO.Compression.dll /r:System.IO.Compression.FileSystem.dll `
    "/out:$stub" $stubSrc
if ($LASTEXITCODE -ne 0) { throw "C# 外壳编译失败" }

# ------------------------------------------------------------------ 6. 拼单文件
Write-Host "[6/6] 拼成单文件 exe"
Remove-Item $Out -Force -ErrorAction SilentlyContinue
$output = [System.IO.File]::Create($Out)
$stubBytes = [System.IO.File]::ReadAllBytes($stub)
$output.Write($stubBytes, 0, $stubBytes.Length)
$zipStream = [System.IO.File]::OpenRead($zipPath)
$zipStream.CopyTo($output)
$zipLength = $zipStream.Length
$zipStream.Close()
$trailer = New-Object byte[] 24
[byte[]]$magic = 0x46, 0x57, 0x53, 0x46, 0x58, 0x31, 0x00, 0x00   # "FWSFX1"
[Array]::Copy($magic, $trailer, 8)
[BitConverter]::GetBytes([int64]$zipLength).CopyTo($trailer, 8)
$output.Write($trailer, 0, 24)
$output.Close()

$info = Get-Item $Out
$hash = (Get-FileHash $Out -Algorithm SHA256).Hash.ToLower()
Write-Host ("完成：{0}  {1:N1} MB" -f $info.Name, ($info.Length / 1MB))
Write-Host ("sha256 {0}" -f $hash)
