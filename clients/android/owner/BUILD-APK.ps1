param(
    [switch]$DebugBuild,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidSdk = $env:ANDROID_SDK_ROOT,
    [string]$SigningDirectory = (Join-Path (Split-Path -Parent $PSScriptRoot) 'android-toolchain\signing')
)
$ErrorActionPreference='Stop'
if(-not $JavaHome){$JavaHome='C:\Program Files\Android\Android Studio\jbr'}
if(-not $AndroidSdk){$AndroidSdk=Join-Path $env:LOCALAPPDATA 'Android\Sdk'}
if(-not(Test-Path -LiteralPath (Join-Path $JavaHome 'bin\java.exe'))){throw 'Set -JavaHome to a compatible JDK (17 or newer).'}
if(-not(Test-Path -LiteralPath (Join-Path $AndroidSdk 'platforms\android-37.0\android.jar'))){throw 'Install Android SDK platform android-37.0, and pass -AndroidSdk if needed.'}
if(-not(Test-Path -LiteralPath (Join-Path $AndroidSdk 'build-tools\36.0.0\apksigner.bat'))){throw 'Install Android SDK build-tools 36.0.0.'}
$previousJava=$env:JAVA_HOME
$previousSdk=$env:ANDROID_SDK_ROOT
try {
    $env:JAVA_HOME=$JavaHome
    $env:ANDROID_SDK_ROOT=$AndroidSdk
    [IO.File]::WriteAllText((Join-Path $PSScriptRoot 'local.properties'),('sdk.dir='+$AndroidSdk.Replace('\','/').Replace(':','\:')+"`n"),[Text.UTF8Encoding]::new($false))
    $arguments=@('--console','plain','--no-daemon')
    if($DebugBuild){$arguments+=@(':app:testDebugUnitTest',':app:lintDebug',':app:assembleDebug')}
    else {
        $SigningDirectory=[IO.Path]::GetFullPath($SigningDirectory)
        if(-not(Test-Path -LiteralPath $SigningDirectory)){[void][IO.Directory]::CreateDirectory($SigningDirectory)}
        # Keep the key and its password outside the source archive and restrict access.
        $identity=[Security.Principal.WindowsIdentity]::GetCurrent().Name
        & icacls.exe $SigningDirectory /inheritance:r /grant:r ($identity+':(OI)(CI)F') '*S-1-5-18:(OI)(CI)F' | Out-Null
        if($LASTEXITCODE -ne 0){throw 'Could not restrict signing directory permissions.'}
        $signingFile=Join-Path $SigningDirectory 'lethe-signing.properties'
        $keyFile=Join-Path $SigningDirectory 'lethe-android-release.p12'
        if(-not(Test-Path -LiteralPath $signingFile)){
            if(Test-Path -LiteralPath $keyFile){throw 'Signing key exists without its properties; restore the matching properties file.'}
            $random=New-Object byte[] 32
            $rng=[Security.Cryptography.RandomNumberGenerator]::Create()
            try{$rng.GetBytes($random)}finally{$rng.Dispose()}
            $password=([BitConverter]::ToString($random)).Replace('-','').ToLowerInvariant()
            $env:LETHE_SIGN_PASSWORD=$password
            try {
                & (Join-Path $JavaHome 'bin\keytool.exe') -genkeypair -noprompt -keystore $keyFile -storetype PKCS12 -storepass:env LETHE_SIGN_PASSWORD -keypass:env LETHE_SIGN_PASSWORD -alias lethe -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=LETHE Android, OU=Personal Build, O=LETHE'
                if($LASTEXITCODE -ne 0){throw 'Could not generate the LETHE signing key.'}
            } finally {$env:LETHE_SIGN_PASSWORD=$null}
            $properties='storeFile='+$keyFile.Replace('\','/')+"`nstorePassword="+$password+"`nkeyAlias=lethe`nkeyPassword="+$password+"`n"
            [IO.File]::WriteAllText($signingFile,$properties,[Text.UTF8Encoding]::new($false))
            $password=$null;$properties=$null
        }
        $arguments+=('-PletheSigningFile='+$signingFile)
        $arguments+=@(':app:testDebugUnitTest',':app:lintRelease',':app:assembleRelease')
    }
    Push-Location $PSScriptRoot
    try {& (Join-Path $PSScriptRoot 'gradlew.bat') @arguments;if($LASTEXITCODE -ne 0){throw 'Android build or validation failed.'}}
    finally {Pop-Location}
    $variant=if($DebugBuild){'debug'}else{'release'}
    $apk=Join-Path $PSScriptRoot ('app\build\outputs\apk\'+$variant+'\app-'+$variant+'.apk')
    & (Join-Path $AndroidSdk 'build-tools\36.0.0\apksigner.bat') verify --verbose $apk
    if($LASTEXITCODE -ne 0){throw 'APK signature verification failed.'}
    Write-Host ('APK: '+$apk)
} finally {
    $env:JAVA_HOME=$previousJava
    $env:ANDROID_SDK_ROOT=$previousSdk
    $env:LETHE_SIGN_PASSWORD=$null
}
