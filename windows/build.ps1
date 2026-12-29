$ErrorActionPreference = "Stop"
Set-Location "$PSScriptRoot/../softcam"
foreach ($file in @("src/softcam/softcam.cpp", "src/softcamcore/FrameBuffer.cpp", "src/softcamcore/DShowSoftcam.cpp")) {
    $source = [IO.File]::ReadAllText((Resolve-Path $file))
    $source = $source.Replace("DirectShow Softcam", "StreamHelper").Replace("0xaef3b972", "0x924ab1cf")
    [IO.File]::WriteAllText((Resolve-Path $file), $source)
}
$sender = (Resolve-Path "src/softcamcore/SenderAPI.cpp").Path
$source = [IO.File]::ReadAllText($sender)
$clock = 'auto framerate = target->m_frame_buffer.framerate();'
if (!$source.Contains($clock) -and !$source.Contains("auto framerate = 0.0f;")) { throw "Unknown Softcam sender version" }
[IO.File]::WriteAllText($sender, $source.Replace($clock, 'auto framerate = 0.0f;'))
$env:_CL_ = "/MT"
msbuild softcam.sln /m /t:softcam /p:Configuration=Release /p:Platform=x64 /v:minimal
if ($LASTEXITCODE) { exit $LASTEXITCODE }
Remove-Item Env:_CL_
Set-Location $PSScriptRoot
New-Item -Type Directory icons,licenses -Force
Add-Type -AssemblyName System.Drawing
$bitmap = [Drawing.Bitmap]::new(64,64)
$g = [Drawing.Graphics]::FromImage($bitmap)
$g.SmoothingMode = "AntiAlias"
$g.Clear([Drawing.Color]::FromArgb(16,24,34))
$g.FillEllipse([Drawing.Brushes]::Turquoise,8,8,48,48)
$g.FillEllipse([Drawing.Brushes]::MidnightBlue,17,17,30,30)
$g.FillEllipse([Drawing.Brushes]::White,32,20,10,10)
$stream = [IO.File]::Create("$PSScriptRoot/icons/icon.ico")
[Drawing.Icon]::FromHandle($bitmap.GetHicon()).Save($stream)
$stream.Close()
cargo build --release
if ($LASTEXITCODE) { exit $LASTEXITCODE }
$env:PATH = "$PSScriptRoot/../softcam/dist/bin/x64;$env:PATH"
foreach ($fixture in @("red", "1280x720", "1920x1080")) {
    [IO.File]::WriteAllBytes("$PSScriptRoot/src/$fixture.h264", [Convert]::FromBase64String((Get-Content -Raw "$fixture.h264.b64")))
}
cargo test --release
if ($LASTEXITCODE) { exit $LASTEXITCODE }
$packages = (cargo metadata --format-version 1 | ConvertFrom-Json).packages
foreach ($pkg in $packages) {
    if (!$pkg.source) { continue }
    $dir = Split-Path $pkg.manifest_path
    Get-ChildItem $dir -Recurse -File -Include LICENSE*,COPYING* | ForEach-Object {
        $dest = "licenses/$($pkg.name)-$($pkg.version)"
        New-Item -Type Directory $dest -Force | Out-Null
        Copy-Item $_.FullName "$dest/$($_.Name)" -Force
    }
}
iscc setup.iss
if ($LASTEXITCODE) { exit $LASTEXITCODE }
