# Execute real event callbacks and START recovery guards with mocked side effects.
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$tokens=$null;$errors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'LETHE-One.ps1'),[ref]$tokens,[ref]$errors)
if($errors.Count){throw $errors[0].Message}
function Assert-RecoveryUi([bool]$condition,[string]$message){if(-not $condition){throw $message}}
function Get-RecoveryCallback([string]$target,[string]$method){
    $call=$ast.Find({param($n)
        $n -is [Management.Automation.Language.InvokeMemberExpressionAst] -and
        $n.Expression.Extent.Text -eq $target -and $n.Member.Value -eq $method
    },$true)
    if(-not $call -or $call.Arguments.Count -ne 1 -or
        $call.Arguments[0] -isnot [Management.Automation.Language.ScriptBlockExpressionAst]){throw ('Missing callback: '+$target+'.'+$method)}
    return $call.Arguments[0].ScriptBlock.GetScriptBlock()
}
function Read-Json([string]$path){if($script:readFails){throw 'simulated malformed JSON'};return $script:testState}
function Test-LethePreviousBoot($state){return $script:previousBoot}
function Start-LETHE-Action([string]$action){$script:actions+=@($action);return $true}
function Msg([string]$message,[string]$title){$script:messages+=@($message)}
function Request-ApplicationExit {$script:exitRequests++}
function Poll-Action {}
function Refresh-Traffic($state){$script:trafficState=$state}
function Test-SessionProcess([int]$pidValue,[string]$executable,$state){
    $script:identityChecks+=@($pidValue)
    return $script:validIds -contains $pidValue
}
function Reset-RecoveryUi {
    $script:testState=$null;$script:readFails=$false;$script:previousBoot=$false;$script:actions=@();$script:messages=@();$script:exitRequests=0
    $script:identityChecks=@();$script:validIds=@();$script:trafficState='not-called'
    $script:statusTitle=[pscustomobject]@{Text='';ForeColor=$null}
    $script:statusDetail=[pscustomobject]@{Text=''}
    $script:feedback=[pscustomobject]@{Text=''}
    $script:stateFile='mock-state.json';$script:actionProc=$null;$script:lastSession=''
    $script:red='red';$script:teal='teal';$script:Naive='mock-naive.exe';$script:SingBox='mock-sing-box.exe'
}
$connectClick=Get-RecoveryCallback '$connect' 'Add_Click'
$exitClick=Get-RecoveryCallback '$exitBtn' 'Add_Click'
$tick=Get-RecoveryCallback '$timer' 'Add_Tick'

Reset-RecoveryUi
& $connectClick
Assert-RecoveryUi ($actions.Count -eq 1 -and $actions[0] -eq 'start') 'Fresh connection was blocked.'
Reset-RecoveryUi
$script:readFails=$true
& $connectClick
Assert-RecoveryUi ($actions.Count -eq 0 -and $messages.Count -eq 1) 'Malformed state was not reported safely or allowed START.'
Reset-RecoveryUi
$script:testState=[pscustomobject]@{connected=$true;startedAt='2026-10-28T16:24:23+03:00';naivePid=101;enginePid=102;guardianPid=103}
$script:previousBoot=$true
& $connectClick
Assert-RecoveryUi ($actions.Count -eq 1 -and $actions[0] -eq 'start' -and $messages.Count -eq 0) 'Previous-boot session blocked reconnect.'
& $tick
Assert-RecoveryUi ($identityChecks.Count -eq 0 -and $null -eq $trafficState -and $statusTitle.ForeColor -eq $red) 'Previous-boot session queried reused PIDs or old traffic endpoint.'
Assert-RecoveryUi ($statusDetail.Text -match 'Windows') 'Previous-boot state was not explained.'

Reset-RecoveryUi
$script:testState=[pscustomobject]@{connected=$true;startedAt=(Get-Date).ToString('o');naivePid=101;enginePid=102;vpsIp='192.0.2.1';exitIp='192.0.2.2'}
& $connectClick
Assert-RecoveryUi ($actions.Count -eq 0 -and $messages.Count -eq 1) 'Current session allowed duplicate START.'
$script:validIds=@(101,102)
& $tick
Assert-RecoveryUi ($identityChecks.Count -eq 2 -and $statusTitle.ForeColor -eq $teal) 'Verified current engines did not show connected.'
$script:validIds=@(101)
& $tick
Assert-RecoveryUi ($statusTitle.ForeColor -eq $red -and $feedback.Text) 'Mismatched engine identity still showed connected.'
& $exitClick
Assert-RecoveryUi ($exitRequests -eq 1) 'Visible EXIT button bypassed controlled application exit.'

# Exercise the actual guard statements from both connection modes. All operations mocked.
function Test-Path {return $true}
function Read-State {return $script:testState}
function Cleanup-LETHE($state){$script:cleanupCount++;if($script:cleanupFails){throw 'simulated cleanup failure'}}
function Get-Process {$script:processChecks++;return [pscustomobject]@{Id=999;ProcessName='foreign'}}
foreach($relativePath in @('scripts\02-Start-One.ps1','scripts\Start-Udp-H3.ps1')){
    $startAst=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root $relativePath),[ref]$null,[ref]$null)
    $guardAst=$startAst.Find({param($n)
        $n -is [Management.Automation.Language.IfStatementAst] -and
        $n.Extent.Text -match '^if\s*\(Test-Path -LiteralPath \$StateFile\)'
    },$true)
    if(-not $guardAst){throw ('Missing state guard in '+$relativePath)}
    $guard=[scriptblock]::Create($guardAst.Extent.Text)
    $script:testState=[pscustomobject]@{connected=$true;enginePid=101;naivePid=102;guardianPid=103;startProcessPid=999}
    $script:previousBoot=$true;$script:cleanupCount=0;$script:processChecks=0;$script:cleanupFails=$false
    & $guard
    Assert-RecoveryUi ($cleanupCount -eq 1 -and $processChecks -eq 0) ($relativePath+' trusted reused starter/engine PIDs before boot recovery.')
    $script:cleanupFails=$true;$threw=$false
    try{& $guard}catch{$threw=$true}
    Assert-RecoveryUi $threw ($relativePath+' continued after failed previous-boot cleanup.')
    $script:previousBoot=$false;$script:cleanupFails=$false;$script:cleanupCount=0;$threw=$false
    try{& $guard}catch{$threw=$true}
    Assert-RecoveryUi ($threw -and $cleanupCount -eq 0) ($relativePath+' cleaned an existing current-boot session.')
}
# The GUI cannot always read the path of an elevated engine. Test the real
# display-only identity helper using process metadata, without launching an engine.
$identityFunction=$ast.Find({param($n)
    $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'Test-SessionProcess'
},$true)
if(-not $identityFunction){throw 'Missing GUI Test-SessionProcess helper.'}
. ([scriptblock]::Create($identityFunction.Extent.Text))
function Get-Process([int]$Id){return $script:mockProcess}
$expectedEngine=Join-Path $root 'engine\sing-box.exe'
$identityState=[pscustomobject]@{startedAt='2026-10-28T16:24:23+03:00';stageSince='2026-10-28T13:24:31Z'}
function Reset-IdentityProcess {
    $script:mockProcess=[pscustomobject]@{Id=102;ProcessName='sing-box';Path='';StartTime=([DateTimeOffset]::Parse('2026-10-28T13:24:27Z')).UtcDateTime}
}
Reset-IdentityProcess
Assert-RecoveryUi (Test-SessionProcess 102 $expectedEngine $identityState) 'Elevated engine with unreadable Path and valid session creation time was rejected.'
$script:mockProcess.Path=$expectedEngine
Assert-RecoveryUi (Test-SessionProcess 102 $expectedEngine $identityState) 'Engine with exact path and valid session creation time was rejected.'
$script:mockProcess.Path=Join-Path $root 'foreign\sing-box.exe'
Assert-RecoveryUi (-not (Test-SessionProcess 102 $expectedEngine $identityState)) 'Known foreign engine path was accepted.'
Reset-IdentityProcess
$script:mockProcess.ProcessName='msedgewebview2'
Assert-RecoveryUi (-not (Test-SessionProcess 102 $expectedEngine $identityState)) 'Reused PID with a different process name was accepted.'
Reset-IdentityProcess
$script:mockProcess.StartTime=([DateTimeOffset]::Parse('2026-10-28T13:24:22Z')).UtcDateTime
Assert-RecoveryUi (-not (Test-SessionProcess 102 $expectedEngine $identityState)) 'Engine created before the session was accepted.'
Reset-IdentityProcess
$script:mockProcess.StartTime=([DateTimeOffset]::Parse('2026-10-28T13:24:32Z')).UtcDateTime
Assert-RecoveryUi (-not (Test-SessionProcess 102 $expectedEngine $identityState)) 'Reused PID created after connection completion was accepted.'
Reset-IdentityProcess
foreach($invalidState in @($null,[pscustomobject]@{},[pscustomobject]@{startedAt=$identityState.startedAt},[pscustomobject]@{stageSince=$identityState.stageSince},[pscustomobject]@{startedAt='invalid';stageSince=$identityState.stageSince},[pscustomobject]@{startedAt=$identityState.startedAt;stageSince='invalid'})){
    Assert-RecoveryUi (-not (Test-SessionProcess 102 $expectedEngine $invalidState)) 'Missing or invalid session timestamp was accepted.'
}
$script:mockProcess=[pscustomobject]@{Id=102;ProcessName='sing-box';Path=''}
Assert-RecoveryUi (-not (Test-SessionProcess 102 $expectedEngine $identityState)) 'Process without creation time was accepted.'
$script:mockProcess=$null
Assert-RecoveryUi (-not (Test-SessionProcess 102 $expectedEngine $identityState)) 'Missing process was accepted.'
Reset-IdentityProcess
Assert-RecoveryUi (-not (Test-SessionProcess 0 $expectedEngine $identityState)) 'Invalid PID was accepted.'
Write-Host 'PASS: reconnect and EXIT callbacks, malformed state handling, previous-boot display, GUI engine identity, and HTTPS/UDP recovery guards.'
