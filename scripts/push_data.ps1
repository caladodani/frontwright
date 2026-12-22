# Push ONLY the data folders Frontwright needs from YOUR OWN game install to a connected Android device.
# Usage: .\scripts\push_data.ps1 -Source "C:\...\Hearts of Iron IV" [-BaseOnly]
# Never deletes anything on the device. gfx/fonts is pushed without its CJK sub folders (chinese, japanese, korean).
param(
    [Parameter(Mandatory = $true)][string]$Source,
    [switch]$BaseOnly
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path $Source -PathType Container)) { throw "Install path not found: $Source" }
$dst = '/sdcard/Android/data/io.cwmobile/files/gamedata'
$folders = @('common', 'history', 'map', 'localisation/english', 'events')
if (-not $BaseOnly) {
    $folders += @('interface', 'gfx/interface', 'gfx/flags', 'gfx/leaders', 'gfx/event_pictures', 'gfx/texticons', 'gfx/loadingscreens', 'gfx/maparrows', 'map/terrain')
}
adb get-state | Out-Null
foreach ($f in $folders) {
    $local = Join-Path $Source ($f -replace '/', '\')
    if (-not (Test-Path $local -PathType Container)) { Write-Host "Skipping missing folder: $f"; continue }
    $idx = $f.LastIndexOf('/')
    $target = if ($idx -ge 0) { "$dst/" + $f.Substring(0, $idx) } else { $dst }
    Write-Host "Pushing $f -> $target/"
    adb shell mkdir -p $target
    adb push $local "$target/"
}
if (-not $BaseOnly) {
    $fontDir = Join-Path $Source 'gfx\fonts'
    if (Test-Path $fontDir -PathType Container) {
        Write-Host "Pushing gfx/fonts (top level files only) -> $dst/gfx/fonts/"
        adb shell mkdir -p "$dst/gfx/fonts"
        Get-ChildItem $fontDir -File | ForEach-Object { adb push $_.FullName "$dst/gfx/fonts/" | Out-Null }
    }
}
Write-Host 'Done. Start Frontwright (press Retry if it shows the instructions screen).'
