$ErrorActionPreference='Stop'
$project=Split-Path -Parent $PSScriptRoot
$downloads=Join-Path $PSScriptRoot 'downloads'
$libs=Join-Path $project 'app\libs'
$arm64=Join-Path $project 'app\src\main\jniLibs\arm64-v8a'
foreach($path in @($downloads,$libs,$arm64)){[void][IO.Directory]::CreateDirectory($path)}
$dependencies=Get-Content -LiteralPath (Join-Path $PSScriptRoot 'dependencies.lock.json') -Raw | ConvertFrom-Json
foreach($item in $dependencies){
    $destination=Join-Path $downloads $item.Name
    if(-not(Test-Path -LiteralPath $destination) -or (Get-FileHash -Algorithm SHA256 -LiteralPath $destination).Hash -ine $item.Hash){
        Invoke-WebRequest -Uri $item.Url -OutFile $destination
    }
    if((Get-FileHash -Algorithm SHA256 -LiteralPath $destination).Hash -ine $item.Hash){throw ('Checksum mismatch: '+$item.Name)}
}
Copy-Item -LiteralPath (Join-Path $downloads 'hev-socks5-tunnel.aar') -Destination (Join-Path $libs 'hev-socks5-tunnel.aar') -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive=[IO.Compression.ZipFile]::OpenRead((Join-Path $downloads 'naiveproxy-plugin-v154.0.8037.49-5-arm64-v8a.apk'))
try{
    [IO.Compression.ZipFileExtensions]::ExtractToFile($archive.GetEntry('lib/arm64-v8a/libnaive.so'),(Join-Path $arm64 'libnaive.so'),$true)
}finally{$archive.Dispose()}
# The upstream CLI archive is kept for provenance only: its ELF has 4 KiB
# LOAD alignment. Preserve the included 16 KiB LETHE source build.
$original=Join-Path $downloads 'sing-box-1.14.4-android-arm64'
& tar -xzf (Join-Path $downloads 'sing-box-1.14.4-android-arm64.tar.gz') -C $downloads
if($LASTEXITCODE -ne 0){throw 'Cannot extract upstream sing-box'}
if(-not(Test-Path -LiteralPath (Join-Path $arm64 'libsingbox.so'))){
    throw 'Build sing-box with native/Build-SingBox-Android.sh to obtain the required 16 KiB Android binary.'
}
Write-Host 'Verified Android engine dependencies restored.'
