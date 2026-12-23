param([Parameter(Mandatory=$true)][string]$Serial,
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [ValidateSet('Inspect','Wifi','Track','Stop')][string]$Mode='Inspect',
    [string]$Package='com.xinhaoshaobin.app.publicedition.debug')
$ErrorActionPreference='Stop'
$pkg=$Package
# adb/uiautomator emit UTF-8; Windows PowerShell 5.1 otherwise decodes it as the
# OEM code page (CP936 here), making every Chinese label match fail.
try {
    [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
    $OutputEncoding = [Console]::OutputEncoding
} catch { }
function Device {
    $result = & $Adb -s $Serial @args
    if ($LASTEXITCODE) { throw "ADB command failed: $($args[0])" }
    $result
}
function Check-App {
    $focus = (Device shell dumpsys window | Select-String 'mCurrentFocus=' | Out-String)
    if (-not $focus.Contains("$pkg/")) { throw 'Debug app not in foreground. No input sent.' }
}
function Snapshot {
    Check-App
    $raw = (Device exec-out uiautomator dump /dev/tty) -join ''
    if ($raw -notmatch '(?s)<hierarchy.*</hierarchy>') { throw 'No accessibility snapshot' }
    $tree = [xml]$Matches[0]
    $tree.SelectNodes("//node[@package='$pkg']")
}
function Tap-Label([string]$pattern) {
    $nodes = @(Snapshot | Where-Object { $_.text -match $pattern -and $_.enabled -eq 'true' })
    if ($nodes.Count -ne 1 -or $nodes[0].bounds -notmatch '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') { throw "Expected one control: $pattern" }
    $x = [int](([int]$Matches[1]+[int]$Matches[3])/2)
    $y = [int](([int]$Matches[2]+[int]$Matches[4])/2)
    Check-App
    Device shell input tap $x $y
    Start-Sleep -Milliseconds 550
}
function Report {
    $nodes = @(Snapshot)
    $labels = $nodes | Where-Object { $_.text -match '^(卡槽1|卡槽2|WiFi|地图|更多|刷新|● 实时刷新|○ 已暂停|● 开始|■ 停止|■ 已满 / 停止|全部|2\.4G|5G|6G|NR|LTE|已收到新热点观测|系统未接受扫描.*|未收到新热点观测.*|暂无法请求扫描.*|Wi-Fi 已开启.*|WiFi 未开启|当前筛选频段.*|请打开系统定位.*|请授予应用.*)$' } | ForEach-Object { $_.text }
    Write-Output ($labels -join ' / ')
    Write-Output ('RF fields: ' + @($nodes | Where-Object { $_.text -match '^-\d+ dBm$' }).Count + '; stale tags: ' + @($nodes | Where-Object { $_.text -match '数据未更新' }).Count)
    $svc = (Device shell dumpsys activity services $pkg | Select-String 'isForeground=true' | Out-String)
    Write-Output ('FGS=' + $svc.Contains('isForeground=true') + '; location only=' + $svc.Contains('types=0x00000008'))
}
if ($Mode -eq 'Wifi') {
    Tap-Label '^卡槽2$'; Report
    Tap-Label '^WiFi$'; Report
    Tap-Label '^● 实时刷新$'; Report
    Tap-Label '^刷新$'; Report
    Start-Sleep -Seconds 5
    Report
    Tap-Label '^○ 已暂停$'; Tap-Label '^卡槽1$'; Report
} elseif ($Mode -eq 'Track') {
    Tap-Label '^地图$'; Report
    Tap-Label '^● 开始$'
    try {
        Start-Sleep -Seconds 6
        Report
    } finally {
        Tap-Label '^■ 停止$'
    }
    Report
} elseif ($Mode -eq 'Stop') {
    Tap-Label '^■ 停止$'; Report
} else { Report }
