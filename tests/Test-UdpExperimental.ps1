# Offline compatibility checks. Never connect, bind TUN or touch Windows routes.
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'Test-Cleanup.ps1')
$binary=Join-Path $root 'engine\sing-box.exe'
$source=Join-Path $root 'scripts\tun.template.json'
$work=Join-Path ([IO.Path]::GetTempPath()) ('LETHE-udp-test-'+[Guid]::NewGuid().ToString('N'))
New-Item -Path $work -ItemType Directory -Force | Out-Null
try{
    $cfg=Get-Content -LiteralPath $source -Raw -Encoding UTF8 | ConvertFrom-Json
    $h3=[pscustomobject]@{type='hysteria2';tag='lethe-h3';server='127.0.0.1';server_port=443;
        password='fake_private_password_0123456789_abcd';
        tls=[pscustomobject]@{enabled=$true;server_name='vpn.example.org';insecure=$false;alpn=@('h3')}}
    $cfg.outbounds=@($h3)
    $cfg.route.final='lethe-h3'
    $cfg.route.rules=@($cfg.route.rules | Where-Object { -not ($_.network -eq 'udp' -and $_.action -eq 'reject') })
    $cfg.dns.servers[0].detour='lethe-h3'
    $cfg.inbounds[0].route_exclude_address[0]='127.0.0.1/32'
    $cfg | Add-Member -MemberType NoteProperty -Name experimental -Value ([pscustomobject]@{
        clash_api=[pscustomobject]@{external_controller='127.0.0.1:19090';secret='testonly'}}) -Force
    $tun=Join-Path $work 'tun.json'
    [IO.File]::WriteAllText($tun,($cfg|ConvertTo-Json -Depth 40),[Text.UTF8Encoding]::new($false))
    & $binary check -c $tun
    if($LASTEXITCODE -ne 0){throw 'Hysteria2 TUN config rejected by packaged sing-box.'}
    $rules=@($cfg.route.rules | Where-Object { $_.network -eq 'udp' -and $_.action -eq 'reject' })
    if($rules.Count -gt 0){throw 'UDP still rejected by experimental route.'}
    $probe=[ordered]@{log=@{level='warn'};
        inbounds=@(@{type='socks';tag='preflight-socks';listen='127.0.0.1';listen_port=19091});
        outbounds=@($h3);route=@{final='lethe-h3'}}
    $preflight=Join-Path $work 'preflight.json'
    [IO.File]::WriteAllText($preflight,($probe|ConvertTo-Json -Depth 20),[Text.UTF8Encoding]::new($false))
    & $binary check -c $preflight
    if($LASTEXITCODE -ne 0){throw 'Hysteria2 preflight SOCKS config rejected by packaged sing-box.'}
    Write-Host 'PASS: Hysteria2 offline TUN and SOCKS preflight checks.'
}finally{
    Remove-LetheTestDirectory $work
}
