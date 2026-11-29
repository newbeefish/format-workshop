# 扒谱引擎基准测试：给定素材跑一遍，输出 耗时 / 解码步数 / 音符数
# 用法： .\work\scripts\bench.ps1 -Clip light12 [-Cache 1] [-Threads 12]
param(
    [string]$Clip = "light12",
    [string]$Cache = "0",
    [int]$Threads = 12,
    [string]$Engine = "C:\Users\Administrator\AppData\Local\Programs\格式作坊\app\engine",
    [string]$Root = ""
)

# python 会往 stderr 写警告，PS 5.1 在 Stop 模式下会抛 NativeCommandError，所以这里用 Continue
$ErrorActionPreference = 'Continue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
if (-not $Root) { $Root = (Get-Location).Path }
$ff = Join-Path (Split-Path $Engine) 'tools\ffmpeg.exe'

$inputs = @{
    "light12" = Join-Path $Root 'work\build-fmt\score-test\light12.wav'
    "clip60"  = Join-Path $Root 'work\build-fmt\score-test\eng-clip60.wav'
    "song"    = 'C:\Users\Administrator\Desktop\Earth, Wind & Fire - Time Machine (Remastered).mp3'
}
$input = $inputs[$Clip]
if (-not $input) { throw "不认识的素材：$Clip" }
if (-not (Test-Path $input)) { throw "找不到素材：$input" }

$out = Join-Path $Root "work\build-fmt\score-test\bench-$Clip-c$Cache"
Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue

$env:FW_CACHE = $Cache
$env:FW_QUANT = ""
# 输出重定向到文件，再按 UTF-8 读回来，避免 PS 5.1 用控制台编码解码导致中文乱码
$logFile = Join-Path $Root "work\build-fmt\score-test\bench-$Clip-c$Cache.log"
$python = Join-Path $Engine 'python\python.exe'
$script = Join-Path $Engine 'transcribe.py'
$manifestPath = Join-Path $out 'manifest.json'
$pyArgs = "-X utf8 `"$script`" --input `"$input`" --out `"$out`" --model mr_mt3 --stems 0 " +
          "--threads $Threads --mode mix --ffmpeg `"$ff`" --manifest `"$manifestPath`""
$started = Get-Date
& cmd.exe /c ("set PYTHONIOENCODING=utf-8&& `"$python`" $pyArgs > `"$logFile`" 2>&1")
$elapsed = ((Get-Date) - $started).TotalSeconds

$log = if (Test-Path $logFile) { Get-Content $logFile -Raw -Encoding UTF8 } else { "" }
$steps = "?"
$m = [regex]::Matches($log, '解码 (\d+) 步'); if ($m.Count -gt 0) { $steps = $m[$m.Count - 1].Groups[1].Value }
$fail = if ($log -match '失败|Traceback|InferenceError') { "有错误" } else { "OK" }

$notes = 0
$tracks = 0
$manifest = Join-Path $out 'manifest.json'
if (Test-Path $manifest) {
    $json = Get-Content $manifest -Raw -Encoding UTF8 | ConvertFrom-Json
    $tracks = @($json.tracks).Count
    foreach ($track in $json.tracks) {
        foreach ($part in $track.parts) { $notes += [int]$part.noteCount }
    }
}

$result = [ordered]@{
    clip    = $Clip
    cache   = $Cache
    threads = $Threads
    seconds = [math]::Round($elapsed, 1)
    steps   = $steps
    notes   = $notes
    tracks  = $tracks
    status  = $fail
}
($result | ConvertTo-Json -Compress)
