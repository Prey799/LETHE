# Exercise real recovery functions with mocked OS, process, route and file APIs.
# No user process, network route or runtime file is changed by this test.
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$parseErrors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'scripts/Common.ps1'),[ref]$null,[ref]$parseErrors)
if($parseErrors.Count){throw $parseErrors[0].Message}
foreach($name in @('Test-LethePreviousBoot','Cleanup-LETHE')){
    $fn=$ast.Find({param($n)$n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name},$true)
    if(-not $fn){throw ('Missing function: '+$name)}
    . ([scriptblock]::Create($fn.Extent.Text))
}
function Assert-Recovery([bool]$condition,[string]$message){if(-not $condition){throw $message}}
$Runtime='C:\LETHE-test-only\runtime'
$StateFile=Join-Path $Runtime 'state.json'
$NaiveConfig=Join-Path $Runtime 'naive.secret.json'
$ConfigFile=Join-Path $Runtime 'tun.json'
$udpSecret=Join-Path $Runtime 'udp-probe.secret.json'
function Reset-RecoveryCase {
    $script:letheBootReadAttempted=$false;$script:letheBootUtc=$null
    $script:bootTime=[datetime]::Parse('2025-01-02T12:00:00Z').ToUniversalTime()
    $script:bootFails=$false;$script:bootReads=0
    $script:calls=New-Object System.Collections.Generic.List[string]
    $script:files=@{}
    foreach($path in @($StateFile,$NaiveConfig,$ConfigFile,$udpSecret)){$script:files[$path]=$true}
    $script:failDelete='';$script:guardianFails=$false;$script:routeMode='physical';$script:routeReads=0
}
function New-RecoveryState([string]$startedAt='2025-01-02T11:59:00Z') {
    return [pscustomobject]@{
        startedAt=$startedAt;connected=$true;routeCreated=$true
        guardianPid=1101;enginePid=1102;udpProbePid=1103;naivePid=1104
        mode='udp-h3';vpsIp='192.0.2.1';ifIndex=13;gateway='192.0.2.254'
    }
}
function Get-CimInstance {
    param([string]$ClassName,[string]$ErrorAction)
    if($ClassName -ne 'Win32_OperatingSystem'){throw 'Unexpected CIM request in recovery test'}
    $script:bootReads++
    if($script:bootFails){throw 'Mock OS query failure'}
    return [pscustomobject]@{LastBootUpTime=$script:bootTime}
}
function Stop-OwnGuardian($s){$script:calls.Add('guardian');if($script:guardianFails){throw 'Guardian PID does not match managed script'}}
function Stop-OwnEngine($s){$script:calls.Add('engine')}
function Stop-OwnUdpProbe($s){$script:calls.Add('udp')}
function Stop-OwnNaive($s){$script:calls.Add('naive')}
function Remove-OwnRoute($s){$script:calls.Add('route')}
function Test-Path {param([string]$LiteralPath) return $script:files.ContainsKey($LiteralPath)}
function Remove-Item {
    param([string]$LiteralPath,[switch]$Force,[string]$ErrorAction)
    if(-not $script:files.ContainsKey($LiteralPath)){throw 'Unexpected file deletion in recovery test'}
    if($LiteralPath -eq $script:failDelete){throw 'Mock file deletion failure'}
    $script:files.Remove($LiteralPath)
}
function Find-NetRoute {
    param([string]$RemoteIPAddress,[string]$ErrorAction)
    $script:routeReads++
    if($script:routeMode -eq 'offline'){throw 'Mock no public route'}
    $alias=if($script:routeMode -eq 'tun'){'LETHE-TUN'}else{'Ethernet'}
    return [pscustomobject]@{CimClass=[pscustomobject]@{CimClassName='MSFT_NetRoute'};InterfaceAlias=$alias}
}
function Get-NetRoute {param([string]$InterfaceAlias,[string]$ErrorAction) return @()}
function Start-Sleep {param([int]$Milliseconds)}

Reset-RecoveryCase
$old=New-RecoveryState
Assert-Recovery (Test-LethePreviousBoot $old) 'Legacy startedAt did not detect a previous boot.'
Assert-Recovery (Test-LethePreviousBoot (New-RecoveryState '2025-01-02T14:59:00+03:00')) 'Timestamp offset was not normalized.'
Assert-Recovery (-not (Test-LethePreviousBoot (New-RecoveryState '2025-01-02T12:00:00Z'))) 'State at the boot time was treated as old.'
Assert-Recovery (-not (Test-LethePreviousBoot (New-RecoveryState '2025-01-02T12:01:00Z'))) 'Current boot state was treated as old.'
Assert-Recovery ($script:bootReads -eq 1) 'OS boot time was not cached.'
Cleanup-LETHE $old
Assert-Recovery ($script:calls.Count -eq 0) 'Previous-boot PID or route ownership was acted upon.'
Assert-Recovery ($script:files.Count -eq 0) 'Previous-boot state or transient secrets remain.'
Assert-Recovery ($script:routeReads -gt 0) 'Previous-boot recovery skipped TUN route verification.'

Reset-RecoveryCase
foreach($invalid in @($null,[pscustomobject]@{},[pscustomobject]@{startedAt='invalid'},[pscustomobject]@{startedAt=''})){
    Assert-Recovery (-not (Test-LethePreviousBoot $invalid)) 'Invalid or missing state was treated as previous-boot ownership.'
}
Assert-Recovery ($script:bootReads -eq 0) 'Invalid state triggered an unnecessary OS query.'
$script:bootFails=$true
Assert-Recovery (-not (Test-LethePreviousBoot (New-RecoveryState))) 'Failed OS query enabled recovery.'
Assert-Recovery (-not (Test-LethePreviousBoot (New-RecoveryState))) 'Cached failed OS query enabled recovery.'
Assert-Recovery ($script:bootReads -eq 1) 'Failed OS query was not cached.'
Reset-RecoveryCase
$script:bootTime='invalid'
Assert-Recovery (-not (Test-LethePreviousBoot (New-RecoveryState))) 'Invalid OS boot time enabled recovery.'

Reset-RecoveryCase
Cleanup-LETHE (New-RecoveryState '2025-01-02T12:01:00Z')
Assert-Recovery (($script:calls -join ',') -eq 'guardian,engine,udp,naive,route') 'Current-boot cleanup sequence changed.'
Assert-Recovery (-not $script:files.ContainsKey($StateFile)) 'Successful current-boot cleanup kept state.'

Reset-RecoveryCase
$script:guardianFails=$true
$failed=$false
try{Cleanup-LETHE (New-RecoveryState '2025-01-02T12:01:00Z')}catch{$failed=$true}
Assert-Recovery ($failed -and $script:files.ContainsKey($StateFile)) 'Current-boot guardian mismatch was ignored or state removed.'
Assert-Recovery (($script:calls -join ',') -eq 'guardian,engine,udp,naive,route') 'Current-boot cleanup stopped attempting other owned resources after an error.'

Reset-RecoveryCase
$script:routeMode='tun';$failed=$false
try{Cleanup-LETHE (New-RecoveryState)}catch{$failed=$true}
Assert-Recovery ($failed -and $script:files.ContainsKey($StateFile)) 'Previous-boot state was removed while LETHE-TUN remained selected.'
Assert-Recovery ($script:calls.Count -eq 0) 'Failed previous-boot route verification acted on expired process or route ownership.'

Reset-RecoveryCase
$script:failDelete=$NaiveConfig;$failed=$false
try{Cleanup-LETHE (New-RecoveryState)}catch{$failed=$true}
Assert-Recovery ($failed -and $script:files.ContainsKey($StateFile)) 'Failed Naive secret cleanup did not preserve state.'
Reset-RecoveryCase
$script:failDelete=$ConfigFile;$failed=$false
try{Cleanup-LETHE (New-RecoveryState)}catch{$failed=$true}
Assert-Recovery ($failed -and $script:files.ContainsKey($StateFile)) 'Failed UDP secret cleanup did not preserve state.'

Reset-RecoveryCase
$script:routeMode='offline'
Cleanup-LETHE (New-RecoveryState)
Assert-Recovery (-not $script:files.ContainsKey($StateFile)) 'Offline recovery failed despite absence of LETHE-TUN routes.'
Write-Host 'PASS: cached boot detection, legacy timestamps, expired PID and route ownership, unchanged current-boot cleanup, conservative failures and offline recovery.'
