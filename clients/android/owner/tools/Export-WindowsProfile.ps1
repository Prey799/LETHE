param(
    [string]$ProfileDirectory = (Join-Path $env:LOCALAPPDATA 'LETHE-One'),
    [Parameter(Mandatory=$true)][string]$Destination,
    [Parameter(Mandatory=$true)][string]$KeyDestination
)
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.Security
function Read-PrivateJson([string]$name) {
    $path=Join-Path $ProfileDirectory $name
    if(-not(Test-Path -LiteralPath $path)){return $null}
    $cipher=[Convert]::FromBase64String([IO.File]::ReadAllText($path))
    $plain=[Security.Cryptography.ProtectedData]::Unprotect($cipher,$null,[Security.Cryptography.DataProtectionScope]::CurrentUser)
    try{return [Text.Encoding]::UTF8.GetString($plain)}finally{[Array]::Clear($plain,0,$plain.Length)}
}
$settings=Get-Content -LiteralPath (Join-Path $ProfileDirectory 'settings.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$ssh=Get-Content -LiteralPath (Join-Path $ProfileDirectory 'deploy-settings.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$sshSecrets=(Read-PrivateJson 'deploy-secrets.dpapi') | ConvertFrom-Json
$proxy=Read-PrivateJson 'profile.dpapi'
if(-not $proxy){throw 'No saved VPN profile.'}
$udpText=Read-PrivateJson 'udp.dpapi'
$udp=if($udpText){$udpText | ConvertFrom-Json}else{$null}
$mobileSettings=[ordered]@{}
foreach($name in @('vpsIp','vpsDomain','exitIp','tunMtu','healthFailLimit','transportMode','udpPort')){$mobileSettings[$name]=$settings.$name}
$mobileSsh=[ordered]@{}
foreach($name in @('sshHost','sshPort','sshUser','authMode','hostFingerprint','email')){$mobileSsh[$name]=$ssh.$name}
$mobileSsh.sshPassword=[string]$sshSecrets.sshPassword
$mobileSsh.keyPassphrase=[string]$sshSecrets.keyPassphrase
$mobileSsh.privateKey=if($ssh.authMode -eq 'key'){
    if(-not(Test-Path -LiteralPath $ssh.keyPath -PathType Leaf)){throw 'Saved private SSH key is missing.'}
    [IO.File]::ReadAllText($ssh.keyPath)
}else{''}
$profile=[ordered]@{schemaVersion=1;settings=$mobileSettings;proxyUrl=$proxy;udp=$udp;ssh=$mobileSsh}
$bytes=[Text.Encoding]::UTF8.GetBytes(($profile | ConvertTo-Json -Depth 12 -Compress))
$rng=[Security.Cryptography.RandomNumberGenerator]::Create()
$salt=New-Object byte[] 16;$iv=New-Object byte[] 16;$secret=New-Object byte[] 16
$rng.GetBytes($salt);$rng.GetBytes($iv);$rng.GetBytes($secret);$rng.Dispose()
$password=[Convert]::ToBase64String($secret).TrimEnd('=').Replace('+','-').Replace('/','_')
$kdf=[Security.Cryptography.Rfc2898DeriveBytes]::new($password,$salt,210000,[Security.Cryptography.HashAlgorithmName]::SHA256)
$derived=$kdf.GetBytes(64);$kdf.Dispose()
$aes=[Security.Cryptography.Aes]::Create();$aes.Mode='CBC';$aes.Padding='PKCS7'
$aes.Key=[byte[]]$derived[0..31];$aes.IV=$iv
$encryptor=$aes.CreateEncryptor()
try{$ciphertext=$encryptor.TransformFinalBlock($bytes,0,$bytes.Length)}finally{$encryptor.Dispose();$aes.Dispose();[Array]::Clear($bytes,0,$bytes.Length)}
$macKey=[byte[]]$derived[32..63]
$hmac=[Security.Cryptography.HMACSHA256]::new($macKey)
$authenticated=[byte[]]([Text.Encoding]::ASCII.GetBytes('LETHE1')+$salt+$iv+$ciphertext)
$mac=$hmac.ComputeHash($authenticated);$hmac.Dispose();[Array]::Clear($derived,0,$derived.Length)
$envelope=[ordered]@{format='lethe-encrypted-v1';iterations=210000;salt=[Convert]::ToBase64String($salt);iv=[Convert]::ToBase64String($iv);ciphertext=[Convert]::ToBase64String($ciphertext);mac=[Convert]::ToBase64String($mac)}
[IO.File]::WriteAllText([IO.Path]::GetFullPath($Destination),($envelope | ConvertTo-Json -Compress),[Text.UTF8Encoding]::new($false))
$instructions="LETHE Android — ключ сохранённого профиля`r`n`r`n$password`r`n`r`nВведите или вставьте этот ключ при первом запуске APK.`r`nПрофиль содержит ваши настройки VPN и управления VPS.`r`nХраните ключ отдельно от APK и не передавайте его другим людям.`r`n"
[IO.File]::WriteAllText([IO.Path]::GetFullPath($KeyDestination),$instructions,[Text.UTF8Encoding]::new($true))
Write-Host 'Encrypted profile exported. VPN and SSH secrets were not printed.'
