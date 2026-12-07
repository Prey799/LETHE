$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$ui = Get-Content -LiteralPath (Join-Path $root 'LETHE-One.ps1') -Raw -Encoding UTF8
if ($ui -notmatch 'LETHE \| 0\.7\.4\.3') { throw 'Incorrect version in app title' }
if ($ui -notmatch 'PictureBoxSizeMode\]::Zoom') { throw 'Banner might be distorted' }
if ($ui -notmatch 'LetheDarkWindowChrome') { throw 'Dark titlebar support missing' }
foreach ($rel in @('scripts\Settings-Panel.ps1','scripts\Deployment-Panel.ps1')) {
    if ((Get-Content -LiteralPath (Join-Path $root $rel) -Raw -Encoding UTF8) -notmatch 'Set-LetheDarkTitleBar') {
        throw ('Missing dark titlebar in '+$rel)
    }
}
Write-Host 'PASS: UI title, banner aspect handling, and dark window chrome hooks.'
