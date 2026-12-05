<#
.SYNOPSIS
    把构建好的 .spmod 安装到本机 Salt Player for Windows（手动安装路径）。

.DESCRIPTION
    目标目录 = <DataRoot>\workshop\plugins\plugin-<pluginId>-<version>\
    宿主在运行时占用插件目录，所以要求宿主已完全退出；同 Plugin-Id 的旧版本目录会被归档
    （PF4J 以 Plugin-Id 为键，只加载先扫描到的目录，旧目录留着会让新版本静默不生效）。

    本脚本不修改 enabled.txt / permissions.json —— 启用与授权由宿主 UI 完成。

.PARAMETER Spmod     .spmod 路径；缺省取 build\dist 下最新。
.PARAMETER DataRoot  用户数据根目录；缺省 $env:APPDATA\Salt Player for Windows。
.PARAMETER Force     目标目录或同 Plugin-Id 旧目录已存在时，先归档再安装。
.PARAMETER DryRun    只报告将要做什么，不写盘。
#>
[CmdletBinding()]
param(
    [string] $Spmod,
    [string] $DataRoot,
    [switch] $Force,
    [switch] $DryRun
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 3.0

$ProcName = 'Salt Player for Windows'
$RepoRoot = Split-Path -Parent $PSScriptRoot
$Project = Get-Content (Join-Path $RepoRoot 'project.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$PluginId = $Project.pluginId
$Version = $Project.version

function Step { param([string] $m) Write-Host ''; Write-Host "▶ $m" -ForegroundColor Cyan }
function Ok { param([string] $m) Write-Host "  ✓ $m" -ForegroundColor Green }
function Warn { param([string] $m) Write-Host "  ! $m" -ForegroundColor Yellow }
function Err { param([string] $m) Write-Host "  ✗ $m" -ForegroundColor Red }

if (-not $DataRoot) { $DataRoot = Join-Path $env:APPDATA 'Salt Player for Windows' }
$DataRoot = [System.IO.Path]::GetFullPath($DataRoot)
$PluginsDir = Join-Path $DataRoot 'workshop\plugins'
$TargetName = "plugin-$PluginId-$Version"
$Target = Join-Path $PluginsDir $TargetName

Step '1/4 检查宿主是否在运行'
$procs = @(Get-Process -Name $ProcName -ErrorAction SilentlyContinue)
if ($procs.Count -gt 0 -and -not $DryRun) {
    Err "检测到 $ProcName 正在运行（$($procs.Count) 个进程）。请完全退出（含托盘）后重试。"
    exit 1
}
if ($procs.Count -gt 0) { Warn '宿主在运行，但 -DryRun 不写盘，继续预演' } else { Ok '宿主未运行' }

Step '2/4 定位产物'
if (-not $Spmod) {
    $candidates = @(Get-ChildItem (Join-Path $RepoRoot 'build\dist') -Filter "plugin-$PluginId-*.spmod" -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending)
    if ($candidates.Count -eq 0) { Err 'build\dist 下没有 .spmod，请先运行 python tools/build.py'; exit 2 }
    $Spmod = $candidates[0].FullName
}
if (-not (Test-Path -LiteralPath $Spmod)) { Err "找不到 $Spmod"; exit 2 }
Ok "$Spmod"

Step '3/4 检查同 Plugin-Id 的旧目录'
$existing = @(Get-ChildItem $PluginsDir -Directory -Filter "plugin-$PluginId-*" -ErrorAction SilentlyContinue)
if ($existing.Count -gt 0) {
    foreach ($dir in $existing) { Warn "已存在：$($dir.Name)" }
    if (-not $Force -and -not $DryRun) {
        Err '存在同 Plugin-Id 的旧版本目录；加 -Force 会先归档再安装'
        exit 6
    }
}

Step '4/4 安装'
if ($DryRun) {
    Warn "-DryRun：将归档 $($existing.Count) 个旧目录并解压到 $Target"
    exit 0
}

New-Item -ItemType Directory -Force -Path $PluginsDir | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$archiveRoot = Join-Path $DataRoot '_archive'
foreach ($dir in $existing) {
    New-Item -ItemType Directory -Force -Path $archiveRoot | Out-Null
    $dest = Join-Path $archiveRoot "$($dir.Name)-$stamp"
    Move-Item -LiteralPath $dir.FullName -Destination $dest
    Ok "已归档旧目录 → $dest"
}
if (Test-Path -LiteralPath $Target) { Remove-Item -LiteralPath $Target -Recurse -Force }
New-Item -ItemType Directory -Force -Path $Target | Out-Null

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($Spmod)
try {
    $root = [System.IO.Path]::GetFullPath($Target)
    foreach ($entry in $zip.Entries) {
        if ([string]::IsNullOrEmpty($entry.Name)) { continue }   # 目录条目
        $destPath = [System.IO.Path]::GetFullPath((Join-Path $root ($entry.FullName -replace '/', '\')))
        if (-not $destPath.StartsWith($root + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
            Err "拒绝越界条目：$($entry.FullName)"
            exit 7
        }
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $destPath) | Out-Null
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $destPath, $true)
    }
}
finally { $zip.Dispose() }

Ok "已安装到 $Target"
Write-Host ''
Write-Host '下一步：启动 Salt Player → 创意工坊 → 模组管理 → 启用并勾选权限（允许修改应用行为与界面、读取曲库）。' -ForegroundColor Yellow
