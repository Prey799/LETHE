$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$tokens=$null;$errors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'scripts/Deployment-Panel.ps1'),[ref]$tokens,[ref]$errors)
if($errors.Count){throw $errors[0].Message}
# Execute the actual UI workflow with confirmations and process launches stubbed.
# No form is shown and no connection, command or deletion reaches a VPS.
foreach($name in @('Request-ServerRemoval','Complete-UdpRemoval','Review-RemovalPlan')){
    $definition=$ast.Find({param($node) $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq $name},$true)
    if(-not $definition){throw ('Missing function: '+$name)}
    Invoke-Expression $definition.Extent.Text
}
$script:actions=New-Object 'System.Collections.Generic.List[string]'
function Launch-Deploy([string]$action){$script:actions.Add($action)}
function Confirm-UdpRemoval {return $script:approveUdp}
function Confirm-Removal($plan) {return $script:approveTcp}
function Assert-Actions([string]$expected){if(($script:actions -join ',') -cne $expected){throw ('Unexpected actions: '+($script:actions -join ','))}}
function Reset-Scenario {
    $script:actions.Clear();$script:approveUdp=$false;$script:approveTcp=$false
    $script:ctx=@{udpInstalled=$true;udpRunning=$true;removable=$true;configKey='original';lastCheck=$null;plan=$null;planTime=$null;planKey=''}
    $script:stateLabel=[pscustomobject]@{Text='';ForeColor=$null}
    $script:summary=[pscustomobject]@{Text=''}
    $script:remove=[pscustomobject]@{Enabled=$false}
    $script:log=New-Object PSObject
    $script:log | Add-Member ScriptMethod AppendText {param($text)}
}
$teal='teal'
$udpSuccess=[pscustomobject]@{status='udp_absent';udpInstalled=$false;configKey='current';message='UDP removed'}
$plan=[pscustomobject]@{configKey='current';message='Verified TCP plan';domain='vpn.example.net';planToken=('a'*64)}

Reset-Scenario
Request-ServerRemoval
Assert-Actions ''
if(-not $ctx.udpInstalled){throw 'Cancelling UDP must preserve state'}

Reset-Scenario
$script:approveUdp=$true
Request-ServerRemoval
Assert-Actions 'udp-remove'
Complete-UdpRemoval $udpSuccess
Assert-Actions 'udp-remove,remove-plan'
if($ctx.udpInstalled -or $ctx.udpRunning){throw 'Successful UDP removal must update state'}
Review-RemovalPlan $plan
Assert-Actions 'udp-remove,remove-plan'
if(-not $remove.Enabled){throw 'Cancelling TCP must allow a new removal plan'}

Reset-Scenario
$script:approveUdp=$true;$script:approveTcp=$true
Request-ServerRemoval
Complete-UdpRemoval $udpSuccess
Review-RemovalPlan $plan
Assert-Actions 'udp-remove,remove-plan,remove'
if($ctx.plan -ne $plan -or $ctx.planKey -ne 'current' -or -not $ctx.planTime){throw 'Confirmed TCP removal needs the fresh reviewed plan'}

foreach($badResult in @(
    [pscustomobject]@{status='error';udpInstalled=$true;message='Service could not stop'},
    [pscustomobject]@{status='udp_absent';udpInstalled=$true;message='Inconsistent report'}
)){
    Reset-Scenario
    $failed=$false
    try{Complete-UdpRemoval $badResult}catch{$failed=$true}
    if(-not $failed){throw 'An unconfirmed UDP removal must stop the workflow'}
    Assert-Actions ''
    if(-not $ctx.udpInstalled){throw 'Failure must not claim UDP was removed'}
}

Reset-Scenario
$ctx.udpInstalled=$false
Request-ServerRemoval
Assert-Actions 'remove-plan'
$script:approveTcp=$true
Review-RemovalPlan $plan
Assert-Actions 'remove-plan,remove'

Reset-Scenario
$ctx.removable=$false
Complete-UdpRemoval $udpSuccess
Assert-Actions ''
Write-Host 'PASS: deployment removal cancellation, success, failed UDP, TCP-only and UDP-only workflows.'
