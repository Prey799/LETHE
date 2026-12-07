# Experimental UDP credentials are independent of NaiveProxy HTTPS credentials.
# No passwords in settings.json, command line or deployment logs.
. "$PSScriptRoot\Profile.ps1"
$UdpProfilePath=Join-Path $ProfileHome 'udp.dpapi'
function Assert-UdpProfile($profile,[string]$domain,[int]$port){
    if(-not $profile -or [string]$profile.domain -cne $domain -or [int]$profile.port -ne $port){
        throw 'UDP профиль не соответствует домену или порту. Проверьте настройку и установку UDP на VPS.'
    }
    if([string]$profile.password -cnotmatch '^[A-Za-z0-9_-]{32,128}$'){
        throw 'UDP профиль содержит недопустимый пароль. Переустановите UDP-профиль.'
    }
}
function Read-UdpProfile([string]$domain,[int]$port){
    if(-not (Test-Path -LiteralPath $UdpProfilePath)){
        throw 'Нет локального UDP-профиля. В разделе «Деплой» выполните «Установить UDP».'
    }
    Add-Type -AssemblyName System.Security -ErrorAction Stop
    try{
        $cipher=[Convert]::FromBase64String([IO.File]::ReadAllText($UdpProfilePath))
        $bytes=[Security.Cryptography.ProtectedData]::Unprotect($cipher,$null,[Security.Cryptography.DataProtectionScope]::CurrentUser)
        $profile=[Text.Encoding]::UTF8.GetString($bytes) | ConvertFrom-Json -ErrorAction Stop
    }catch{throw 'Не удалось прочитать UDP-профиль Windows. Используйте тот же аккаунт Windows.'}
    Assert-UdpProfile $profile $domain $port
    return $profile
}
function New-UdpProfile([string]$domain,[int]$port){
    if($domain -notmatch '^(?:[a-zA-Z0-9-]+\.)+[a-zA-Z0-9-]+$' -or $port -notin @(443,8443)){
        throw 'Неверный домен или порт для нового UDP-профиля.'
    }
    if(Test-Path -LiteralPath $UdpProfilePath){
        try{return Read-UdpProfile $domain $port}
        catch{
            # A valid profile for the old port/domain can be rotated only when
            # user starts a fresh install; corrupt/undecryptable profiles are preserved.
            if($_.Exception.Message -notlike 'UDP профиль не соответствует*'){throw}
        }
    }
    Add-Type -AssemblyName System.Security -ErrorAction Stop
    $random=New-Object byte[] 36
    $rng=[Security.Cryptography.RandomNumberGenerator]::Create()
    try{$rng.GetBytes($random)}finally{$rng.Dispose()}
    $secret=[Convert]::ToBase64String($random).TrimEnd('=').Replace('+','-').Replace('/','_')
    $obj=[ordered]@{domain=$domain;port=$port;password=$secret}
    $plain=[Text.Encoding]::UTF8.GetBytes(($obj | ConvertTo-Json -Compress))
    $cipher=[Security.Cryptography.ProtectedData]::Protect($plain,$null,[Security.Cryptography.DataProtectionScope]::CurrentUser)
    if(-not (Test-Path -LiteralPath $ProfileHome)){
        [void](New-Item -ItemType Directory -Force -Path $ProfileHome)
    }
    $temp=Join-Path $ProfileHome ('udp-'+[Guid]::NewGuid().ToString('N')+'.tmp')
    try{
        [IO.File]::WriteAllText($temp,[Convert]::ToBase64String($cipher),[Text.UTF8Encoding]::new($false))
        Protect-PrivateFile $temp
        Complete-LetheFileWrite $temp $UdpProfilePath
    }finally{
        if(Test-Path -LiteralPath $temp){Remove-Item -LiteralPath $temp -Force}
    }
    return (Read-UdpProfile $domain $port)
}
