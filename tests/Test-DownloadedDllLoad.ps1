$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
[xml]$cfg = Get-Content -LiteralPath (Join-Path $root 'LETHE.exe.config') -Raw
$element = $cfg.configuration.runtime.loadFromRemoteSources
if ($null -eq $element -or [string]$element.enabled -ne 'true') {
    throw 'Download-zone DLL handling not enabled in LETHE.exe.config'
}
$generator = Get-Content -LiteralPath (Join-Path $root 'build\Update-Bindings.ps1') -Raw
if (-not $generator.Contains('loadFromRemoteSources enabled=')) {
    throw 'Config generator would remove download-zone handling on rebuild'
}
Write-Host 'PASS: downloaded DLL config setting and generator are aligned.'
