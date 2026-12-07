# Remove only a GUID-named LETHE test directory directly under TEMP.
function Remove-LetheTestDirectory([string]$path) {
    if ([string]::IsNullOrWhiteSpace($path)) { throw 'Refusing empty test cleanup path.' }
    $tempRoot=[IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd([char[]]@('\','/'))
    $target=[IO.Path]::GetFullPath($path).TrimEnd([char[]]@('\','/'))
    if (-not [string]::Equals([IO.Path]::GetDirectoryName($target),$tempRoot,[StringComparison]::OrdinalIgnoreCase) -or
        [IO.Path]::GetFileName($target) -notmatch '^LETHE-(?:[A-Za-z0-9]+-)+[a-fA-F0-9]{32}$') {
        throw ('Refusing cleanup outside a LETHE test directory: '+$target)
    }
    if (-not (Test-Path -LiteralPath $target)) { return }
    $item=Get-Item -LiteralPath $target -Force
    if (-not $item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw ('Refusing cleanup of a file or reparse point: '+$target)
    }
    $resolved=[IO.Path]::GetFullPath((Resolve-Path -LiteralPath $target).ProviderPath).TrimEnd([char[]]@('\','/'))
    if (-not [string]::Equals($resolved,$target,[StringComparison]::OrdinalIgnoreCase)) {
        throw ('Test cleanup target resolved elsewhere: '+$resolved)
    }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
