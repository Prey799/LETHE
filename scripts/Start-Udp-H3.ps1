# EXPERIMENTAL ONLY. Existing 02-Start-One.ps1 TCP branch remains untouched.
# The UDP server is validated via a SOCKS probe before starting a TUN/Windows route.
. "$PSScriptRoot\Common.ps1"
. "$PSScriptRoot\Udp-Profile.ps1"
Require-Admin
$c=Read-Settings
if($c.transportMode -ne 'udp-h3'){throw 'Неверный выбранный транспорт.'}
$profile=Read-UdpProfile ([string]$c.vpsDomain) ([int]$c.udpPort)
$p=Get-PhysicalGateway $c
if(Test-Path -LiteralPath $StateFile){
    $old=Read-State
    if(Test-LethePreviousBoot $old){
        Write-Host '[RECOVER] Clearing the session from the previous Windows boot.'
        Cleanup-LETHE $old
    } elseif($old -and -not $old.connected -and [int]$old.enginePid -eq 0 -and [int]$old.naivePid -eq 0){
        $oldStarter=if($old.PSObject.Properties['startProcessPid']){[int]$old.startProcessPid}else{0}
        if($oldStarter -le 0 -or (Get-Process -Id $oldStarter -ErrorAction SilentlyContinue)){
            throw 'Предыдущий запуск ещё не завершён. Сначала STOP.'
        }
        Cleanup-LETHE $old
    } else {throw 'Сеанс LETHE уже существует. Сначала нажмите ОТКЛЮЧИТЬ.'}
}
if(-not (Test-Path -LiteralPath $SingBox) -or -not (Test-Path -LiteralPath (Join-Path $Root 'engine\wintun.dll'))){
    throw 'Не найден движок sing-box или Wintun; распакуйте архив целиком.'
}
$h3=[pscustomobject]@{
    type='hysteria2';tag='lethe-h3';server=[string]$c.vpsIp;server_port=[int]$c.udpPort
    password=[string]$profile.password
    tls=[pscustomobject]@{enabled=$true;server_name=[string]$c.vpsDomain;insecure=$false;alpn=@('h3')}
}
$cfg=Get-Content -LiteralPath (Join-Path $PSScriptRoot 'tun.template.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$cfg.inbounds[0].mtu=[int]$c.tunMtu
$cfg.inbounds[0].route_exclude_address[0]=([string]$c.vpsIp+'/32')
$cfg.outbounds=@($h3)
$cfg.route.final='lethe-h3'
# Hysteria2 relays both TCP and UDP; there is NO UDP -> direct bypass.
$cfg.route.rules=@($cfg.route.rules | Where-Object { -not ($_.network -eq 'udp' -and $_.action -eq 'reject') })
$cfg.dns.servers[0].detour='lethe-h3'
$apiListener=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
try{$apiListener.Start();$trafficApiPort=[int]([Net.IPEndPoint]$apiListener.LocalEndpoint).Port}finally{$apiListener.Stop()}
$trafficApiSecret=[Guid]::NewGuid().ToString('N')
$cfg | Add-Member -MemberType NoteProperty -Name experimental -Value ([pscustomobject]@{
    clash_api=[pscustomobject]@{external_controller=('127.0.0.1:'+$trafficApiPort);secret=$trafficApiSecret}
}) -Force
New-Item -ItemType Directory -Path $Runtime -Force | Out-Null
$utf8=[Text.UTF8Encoding]::new($false)
try{
    [IO.File]::WriteAllText($ConfigFile,($cfg | ConvertTo-Json -Depth 40),$utf8)
    Protect-PrivateFile $ConfigFile
    $check=Invoke-LetheProgram $SingBox ('check -c "'+$ConfigFile+'"') 20000
    if($check.ExitCode -ne 0){throw 'sing-box не принял экспериментальную конфигурацию. Сеть Windows не менялась.'}
}catch{
    # Validation takes place before creating a session or routes. Clear credentials.
    if(Test-Path -LiteralPath $ConfigFile){Remove-Item -LiteralPath $ConfigFile -Force -ErrorAction SilentlyContinue}
    throw
}

$s=[ordered]@{
    version='0.7.3-experimental';mode='udp-h3';startedAt=(Get-Date).ToString('o');vpsIp=[string]$c.vpsIp
    ifIndex=$p.Index;gateway=$p.Gateway;routeCreated=$false;enginePid=0;naivePid=0;connected=$false;exitIp=''
    guardianPid=0;guardianMode='native';udpProbePid=0;trafficApiPort=$trafficApiPort;stage='initialized'
    stageSince=(Get-Date).ToUniversalTime().ToString('o');startProcessPid=$PID
}
$committed=$false
$probeFile=Join-Path $Runtime 'udp-probe.secret.json'
$probeProc=$null
try{
    function Set-UdpStage([string]$value){
        $s.stage=$value
        $s.stageSince=[DateTime]::UtcNow.ToString('o')
        Write-State $s
        Write-Host ('[UDP/STAGE] '+$value)
    }
    $s.routeCreated=[bool](Add-TemporaryRoute $c $p)
    Set-UdpStage 'udp-direct-route'
    Assert-RoutePhysical $c $p
    # Verify remote authentication and exit IP without enabling the system-wide VPN.
    $sockListener=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
    try{$sockListener.Start();$probePort=[int]([Net.IPEndPoint]$sockListener.LocalEndpoint).Port}finally{$sockListener.Stop()}
    $probe=[ordered]@{
        log=[ordered]@{level='warn'}
        inbounds=@([ordered]@{type='socks';tag='preflight-socks';listen='127.0.0.1';listen_port=$probePort})
        outbounds=@($h3)
        route=[ordered]@{final='lethe-h3'}
    }
    if(Test-Path -LiteralPath $probeFile){throw 'Остался UDP-профиль проверки. Используйте STOP.'}
    [IO.File]::WriteAllText($probeFile,($probe | ConvertTo-Json -Depth 20),$utf8)
    Protect-PrivateFile $probeFile
    $check=Invoke-LetheProgram $SingBox ('check -c "'+$probeFile+'"') 20000
    if($check.ExitCode -ne 0){throw 'Не прошла проверка UDP-профиля sing-box. TUN не включён.'}
    Set-UdpStage 'udp-preflight'
    $probeProc=[Lethe.NativeProcess]::Start($SingBox,('run -c "'+$probeFile+'"'),(Join-Path $Root 'engine'),
        (Join-Path $Runtime 'udp-preflight.out.log'),(Join-Path $Runtime 'udp-preflight.err.log'))
    $s.udpProbePid=[int]$probeProc.Id
    Set-UdpStage 'udp-preflight-process-started'
    $listening=$false
    for($i=0;$i -lt 24;$i++){
        Start-Sleep -Milliseconds 500
        $probeProc.Refresh()
        if($probeProc.HasExited){throw 'Проверочный UDP-движок завершился. TUN не включён.'}
        $items=@(Get-NetTCPConnection -LocalAddress '127.0.0.1' -LocalPort $probePort -State Listen -ErrorAction SilentlyContinue | Where-Object {$_.OwningProcess -eq $probeProc.Id})
        if($items.Count -gt 0){$listening=$true;break}
    }
    if(-not $listening){throw 'SOCKS-проверка UDP не запустилась. TUN не включён.'}
    $remoteIp=Get-ExitIP ('socks5h://127.0.0.1:'+$probePort)
    if($remoteIp -ne [string]$c.exitIp){
        throw 'UDP/HTTP3 не подтвердил ожидаемый IP выхода; проверьте UDP 443, сертификат, пароль и firewall VPS. TUN не включён.'
    }
    Set-UdpStage 'udp-preflight-verified'
    # Close the preflight process before starting the single managed TUN engine.
    $probeProc.Kill();$probeProc.WaitForExit(10000)|Out-Null
    $probeProc.Dispose();$probeProc=$null
    $s.udpProbePid=0
    Set-UdpStage 'udp-preflight-closed'
    Remove-Item -LiteralPath $probeFile -Force
    $stdout=Join-Path $Runtime 'singbox.out.log'
    $stderr=Join-Path $Runtime 'singbox.err.log'
    Set-UdpStage 'udp-tun-launch'
    if(-not ('Lethe.NativeProcess' -as [type])){Add-Type -Path (Join-Path $Root 'lib\Lethe.Ui.dll')}
    $engine=[Lethe.NativeProcess]::Start($SingBox,('run -c "'+$ConfigFile+'"'),(Join-Path $Root 'engine'),$stdout,$stderr)
    $s.enginePid=[int]$engine.Id
    Set-UdpStage 'udp-tun-started'
    Start-Sleep -Seconds 5
    $engine.Refresh()
    if($engine.HasExited){throw 'UDP sing-box остановился. Проверьте runtime/singbox.err.log.'}
    $selected=@(Find-NetRoute -RemoteIPAddress '1.1.1.1' -ErrorAction Stop | Where-Object {$_.CimClass.CimClassName -eq 'MSFT_NetRoute'})
    if($selected.Count -eq 0 -or $selected[0].InterfaceAlias -notlike '*LETHE*'){
        throw 'Маршрут в Windows не указывает на LETHE-TUN.'
    }
    Set-UdpStage 'udp-tun-exit-check'
    $ip=Get-ExitIP
    if($ip -ne [string]$c.exitIp){throw 'После включения TUN выходной IP не совпал. Возвращаю Windows в исходное состояние.'}
    $s.connected=$true;$s.exitIp=$ip
    Set-UdpStage 'udp-guardian-start'
    $guardian=Join-Path $Root 'LETHE.exe'
    $guardianStart=[Diagnostics.ProcessStartInfo]::new($guardian,'--guardian')
    $guardianStart.UseShellExecute=$false;$guardianStart.CreateNoWindow=$true;$guardianStart.WorkingDirectory=$Root
    $guard=[Diagnostics.Process]::Start($guardianStart)
    $s.guardianPid=[int]$guard.Id
    Set-UdpStage 'connected'
    $committed=$true
    Write-Host ('SUCCESS: LETHE UDP/HTTP3, exit: '+$ip) -ForegroundColor Green
}catch{
    $_.Exception.Data['LetheStage']=[string]$s.stage
    Write-Host ('[UDP/FAILED-STAGE] '+$s.stage) -ForegroundColor Red
    throw
}finally{
    if($probeProc){
        try{if(-not $probeProc.HasExited){$probeProc.Kill();$probeProc.WaitForExit(10000)|Out-Null}}catch{}
        $probeProc.Dispose()
    }
    # The main recovery routine owns the secret file if cleanup is incomplete.
    if($committed -and (Test-Path -LiteralPath $probeFile)){Remove-Item -LiteralPath $probeFile -Force -ErrorAction SilentlyContinue}
    if(-not $committed){
        Write-Warning 'Экспериментальный UDP не запустился. Откатываю свои маршруты и процессы.'
        if(-not (Test-Path -LiteralPath $StateFile)){Write-State $s}
        Cleanup-LETHE $s
    }
}
