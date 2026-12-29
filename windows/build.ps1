$ErrorActionPreference = "Stop"
Set-Location "$PSScriptRoot/../vcam-sample"
python "$PSScriptRoot/vcam/patch_sample.py"
if ($LASTEXITCODE) { exit $LASTEXITCODE }
nuget restore VCamSampleSource/packages.config -PackagesDirectory packages -NonInteractive
if ($LASTEXITCODE) { exit $LASTEXITCODE }
msbuild VCamSampleSource/VCamSampleSource.vcxproj /m /p:Configuration=Release /p:Platform=x64 /p:OutDir="$PSScriptRoot/vcam-output/" /v:minimal
if ($LASTEXITCODE) { exit $LASTEXITCODE }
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
foreach ($fixture in @("red", "1280x720", "1920x1080")) {
    [IO.File]::WriteAllBytes("$PSScriptRoot/src/$fixture.h264", [Convert]::FromBase64String((Get-Content -Raw "$fixture.h264.b64")))
}
cargo test --release -- --test-threads=1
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
