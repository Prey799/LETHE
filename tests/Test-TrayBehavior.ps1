# Execute real UI callbacks against mocks; never launch the app or change network state.
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
Add-Type -AssemblyName System.Windows.Forms
$tokens=$null;$errors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'LETHE-One.ps1'),[ref]$tokens,[ref]$errors)
if($errors.Count){throw $errors[0].Message}
foreach($name in @('Show-LETHE','Hide-LETHE','Read-UISettings','Finish-ApplicationExit','Request-ApplicationExit','Poll-Action')){
    $fn=$ast.Find({param($n)$n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name},$true)
    if(-not $fn){throw ('Missing function: '+$name)}
    . ([scriptblock]::Create($fn.Extent.Text))
}
function Get-LetheCallback([string]$target,[string]$method){
    $call=$ast.Find({param($n)
        $n -is [Management.Automation.Language.InvokeMemberExpressionAst] -and
        $n.Expression.Extent.Text -eq $target -and $n.Member.Value -eq $method
    },$true)
    if(-not $call -or $call.Arguments.Count -ne 1 -or
        $call.Arguments[0] -isnot [Management.Automation.Language.ScriptBlockExpressionAst]){
        throw ('Missing callback: '+$target+'.'+$method)
    }
    return $call.Arguments[0].ScriptBlock.GetScriptBlock()
}
function Assert-Tray([bool]$condition,[string]$message){if(-not $condition){throw $message}}
function New-MockForm {
    $mock=[pscustomobject]@{Visible=$true;ShowInTaskbar=$true;WindowState=[Windows.Forms.FormWindowState]::Minimized;ShowCount=0;HideCount=0;ActivateCount=0;CloseCount=0}
    $mock | Add-Member ScriptMethod Show {$this.Visible=$true;$this.ShowCount++}
    $mock | Add-Member ScriptMethod Hide {$this.Visible=$false;$this.HideCount++}
    $mock | Add-Member ScriptMethod Activate {$this.ActivateCount++}
    $mock | Add-Member ScriptMethod Close {$this.CloseCount++}
    return $mock
}
function New-MockProcess([bool]$ended=$true,[int]$code=0){
    $mock=[pscustomobject]@{HasExited=$ended;ExitCode=$code;Disposed=$false}
    $mock | Add-Member ScriptMethod Dispose {$this.Disposed=$true}
    return $mock
}
function Reset-TrayCase {
    $script:form=New-MockForm
    $script:tray=[pscustomobject]@{Visible=$true}
    $script:feedback=[pscustomobject]@{Text=''}
    $script:connect=[pscustomobject]@{Enabled=$true};$script:disconnect=[pscustomobject]@{Enabled=$true}
    $script:allowClose=$false;$script:pendingExit=$false;$script:actionProc=$null;$script:deployProc=$null
    $script:actionName='';$script:actionFile='mock-action.json';$script:uiFile='mock-ui.json'
    $script:active=$false;$script:launchSucceeds=$true;$script:launched=@();$script:messages=@();$script:result=$null
    $script:ui=[ordered]@{startInTray=$false;closeToTray=$false}
}
function Is-Active {return $script:active}
function Start-LETHE-Action([string]$action){
    $script:launched+=@($action)
    if(-not $script:launchSucceeds){return $false}
    $script:actionName=$action;$script:actionProc=New-MockProcess $false
    return $true
}
function Msg([string]$message,[string]$title){$script:messages+=@($message)}
function Read-Json([string]$path){return $script:result}
$closing=Get-LetheCallback '$form' 'Add_FormClosing'
$exitClick=Get-LetheCallback '$exitMenu' 'Add_Click'
$showClick=Get-LetheCallback '$showMenu' 'Add_Click'
$doubleClick=Get-LetheCallback '$script:tray' 'Add_DoubleClick'

Reset-TrayCase
$script:result=[pscustomobject]@{closeToTray=$false;startInTray=$true}
Read-UISettings
Assert-Tray $script:ui.startInTray 'Saved start-in-tray preference was lost.'
$script:active=$true
$event=[Windows.Forms.FormClosingEventArgs]::new([Windows.Forms.CloseReason]::UserClosing,$false)
& $closing $form $event
Assert-Tray ($event.Cancel -and -not $form.Visible -and -not $form.ShowInTaskbar -and $script:tray.Visible) 'Cross did not hide to tray with legacy closeToTray=false.'
Assert-Tray ($form.CloseCount -eq 0 -and $script:launched.Count -eq 0 -and -not $script:pendingExit) 'Cross started shutdown or a network operation.'
foreach($showCallback in @($showClick,$doubleClick)){
    & $showCallback
    Assert-Tray ($form.Visible -and $form.ShowInTaskbar -and $form.WindowState -eq [Windows.Forms.FormWindowState]::Normal -and $form.ActivateCount -gt 0) 'Tray did not restore and activate window.'
    Hide-LETHE
}
Reset-TrayCase
$event=[Windows.Forms.FormClosingEventArgs]::new([Windows.Forms.CloseReason]::WindowsShutDown,$false)
& $closing $form $event
Assert-Tray (-not $event.Cancel -and $form.HideCount -eq 0) 'Windows shutdown was blocked.'
$script:allowClose=$true
$event=[Windows.Forms.FormClosingEventArgs]::new([Windows.Forms.CloseReason]::UserClosing,$false)
& $closing $form $event
Assert-Tray (-not $event.Cancel -and $form.HideCount -eq 0) 'Authorized final close was blocked.'

Reset-TrayCase
& $exitClick
Assert-Tray ($script:allowClose -and -not $script:tray.Visible -and $form.CloseCount -eq 1) 'Explicit inactive exit did not close app.'
Reset-TrayCase
$script:active=$true
& $exitClick
Assert-Tray ($script:pendingExit -and $script:launched.Count -eq 1 -and $script:launched[0] -eq 'stop' -and $form.CloseCount -eq 0 -and -not $script:allowClose) 'Explicit exit bypassed VPN restoration.'
& $exitClick
Assert-Tray ($script:launched.Count -eq 1) 'Repeated exit launched another stop.'
$script:actionProc.HasExited=$true
$script:result=[pscustomobject]@{action='stop';success=$true}
Poll-Action
Assert-Tray ($form.CloseCount -eq 0 -and -not $script:pendingExit -and $form.Visible -and -not $script:allowClose) 'App closed while VPN state remained after stop.'

Reset-TrayCase
$script:active=$true
& $exitClick
$script:actionProc.HasExited=$true;$script:actionProc.ExitCode=1
$script:result=[pscustomobject]@{action='stop';success=$false}
Poll-Action
Assert-Tray ($form.CloseCount -eq 0 -and -not $script:pendingExit -and $form.Visible -and $script:messages.Count -gt 0) 'Failed restoration was hidden or treated as successful exit.'
Reset-TrayCase
$script:active=$true;$script:launchSucceeds=$false
& $exitClick
Assert-Tray ($form.CloseCount -eq 0 -and -not $script:pendingExit -and $form.Visible) 'Failed stop launch allowed exit.'

Reset-TrayCase
$script:actionProc=New-MockProcess $false;$script:actionName='start'
& $exitClick
Assert-Tray ($script:pendingExit -and $script:launched.Count -eq 0 -and $form.ShowCount -eq 1) 'Exit did not wait for in-flight connection.'
$script:actionProc.HasExited=$true;$script:result=[pscustomobject]@{action='start';success=$true};$script:active=$true
Poll-Action
Assert-Tray ($script:launched.Count -eq 1 -and $script:launched[0] -eq 'stop' -and $form.CloseCount -eq 0) 'Completed connection was not stopped before exit.'
$script:actionProc.HasExited=$true;$script:result=[pscustomobject]@{action='stop';success=$true};$script:active=$false
Poll-Action
Assert-Tray ($script:allowClose -and $form.CloseCount -eq 1 -and -not $script:tray.Visible) 'Successful restoration did not complete exit.'
Reset-TrayCase
$script:deployProc=[pscustomobject]@{}
& $exitClick
Assert-Tray ($form.CloseCount -eq 0 -and -not $script:pendingExit -and $script:messages.Count -eq 1) 'Exit interrupted deployment.'
Write-Host 'PASS: real close/tray callbacks, legacy preference, restore/activate, Windows shutdown, explicit exit and VPN restoration success/failure.'
