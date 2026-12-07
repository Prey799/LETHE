param(
    [string]$Source = (Join-Path $PSScriptRoot '..\assets\lethe-icon.png'),
    [string]$Destination = (Join-Path $PSScriptRoot '..\assets\lethe.ico')
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
# Standard 32-bit DIB icon frames work in Explorer, WinForms, NotifyIcon and csc.
# Keep a separate size for common Windows DPI scales rather than upscaling 16px.
$sizes = @(16,20,24,32,40,48,64,128,256)
$sourceImage = [Drawing.Image]::FromFile([IO.Path]::GetFullPath($Source))
$frames = New-Object 'System.Collections.Generic.List[byte[]]'
try {
    foreach ($size in $sizes) {
        $bitmap = [Drawing.Bitmap]::new($size,$size,[Drawing.Imaging.PixelFormat]::Format32bppArgb)
        $graphics = [Drawing.Graphics]::FromImage($bitmap)
        $stream = [IO.MemoryStream]::new()
        $writer = [IO.BinaryWriter]::new($stream)
        try {
            $graphics.Clear([Drawing.Color]::Transparent)
            $graphics.CompositingMode = [Drawing.Drawing2D.CompositingMode]::SourceCopy
            $graphics.CompositingQuality = [Drawing.Drawing2D.CompositingQuality]::HighQuality
            $graphics.InterpolationMode = [Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
            $graphics.PixelOffsetMode = [Drawing.Drawing2D.PixelOffsetMode]::HighQuality
            $graphics.DrawImage($sourceImage,[Drawing.Rectangle]::new(0,0,$size,$size))
            $maskStride = [int]([Math]::Ceiling($size / 32.0) * 4)
            $writer.Write([uint32]40)
            $writer.Write([int32]$size)
            $writer.Write([int32]($size * 2))
            $writer.Write([uint16]1)
            $writer.Write([uint16]32)
            $writer.Write([uint32]0)
            $writer.Write([uint32]($size * $size * 4 + $maskStride * $size))
            $writer.Write([int32]0)
            $writer.Write([int32]0)
            $writer.Write([uint32]0)
            $writer.Write([uint32]0)
            for ($y = $size - 1; $y -ge 0; $y--) {
                for ($x = 0; $x -lt $size; $x++) {
                    $pixel = $bitmap.GetPixel($x,$y)
                    $writer.Write([byte]$pixel.B)
                    $writer.Write([byte]$pixel.G)
                    $writer.Write([byte]$pixel.R)
                    $writer.Write([byte]$pixel.A)
                }
            }
            for ($y = $size - 1; $y -ge 0; $y--) {
                $mask = New-Object byte[] $maskStride
                for ($x = 0; $x -lt $size; $x++) {
                    if ($bitmap.GetPixel($x,$y).A -eq 0) {
                        $index = [int][Math]::Floor($x / 8.0)
                        $mask[$index] = $mask[$index] -bor (128 -shr ($x % 8))
                    }
                }
                $writer.Write($mask)
            }
            $writer.Flush()
            $frames.Add($stream.ToArray())
        } finally {
            $writer.Dispose(); $stream.Dispose(); $graphics.Dispose(); $bitmap.Dispose()
        }
    }
} finally { $sourceImage.Dispose() }
$output = [IO.File]::Create([IO.Path]::GetFullPath($Destination))
$iconWriter = [IO.BinaryWriter]::new($output)
try {
    $iconWriter.Write([uint16]0)
    $iconWriter.Write([uint16]1)
    $iconWriter.Write([uint16]$sizes.Count)
    $offset = 6 + 16 * $sizes.Count
    for ($i = 0; $i -lt $sizes.Count; $i++) {
        $encodedSize = if ($sizes[$i] -eq 256) { 0 } else { $sizes[$i] }
        $iconWriter.Write([byte]$encodedSize)
        $iconWriter.Write([byte]$encodedSize)
        $iconWriter.Write([byte]0)
        $iconWriter.Write([byte]0)
        $iconWriter.Write([uint16]1)
        $iconWriter.Write([uint16]32)
        $iconWriter.Write([uint32]$frames[$i].Length)
        $iconWriter.Write([uint32]$offset)
        $offset += $frames[$i].Length
    }
    foreach ($frame in $frames) { $iconWriter.Write($frame) }
} finally { $iconWriter.Dispose(); $output.Dispose() }
Write-Host ('Created LETHE icon: ' + ($sizes -join ', ') + ' px')
