param([string]$Runtime = '')
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
Set-Location $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($Runtime)) {
    $Runtime = Get-ChildItem -Path "${env:ProgramFiles(x86)}\Microsoft Visual Studio" -Filter 'vcruntime140.dll' -Recurse -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match '\\x64\\Microsoft\.VC\d+\.CRT\\vcruntime140\.dll$' } |
        Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if ([string]::IsNullOrWhiteSpace($Runtime) -or !(Test-Path -LiteralPath $Runtime)) {
    throw '未找到 x64 vcruntime140.dll，请通过 -Runtime 参数指定路径。'
}
$name='CrossDrop_Windows_x64_v1.0.2'
$destination=Join-Path (Split-Path $PSScriptRoot) "$name.zip"
if(Test-Path -LiteralPath $destination){throw '已有同名发布包，请先确认版本。'}
$remap = @("--remap-path-prefix=$PSScriptRoot=/src")
if ($env:USERPROFILE) { $remap += "--remap-path-prefix=$env:USERPROFILE=/user" }
$env:RUSTFLAGS = (($env:RUSTFLAGS, ($remap -join ' ')) | Where-Object { $_ }) -join ' '
cargo build --offline --release --locked
if($LASTEXITCODE){throw 'Release build failed'}
& ./licenses.ps1
$staging=Join-Path $PSScriptRoot "target/package/$([guid]::NewGuid().ToString('N'))"
$folder=Join-Path $staging $name
New-Item $folder -ItemType Directory -Force | Out-Null
Copy-Item -LiteralPath 'target/release/crossdrop.exe' -Destination (Join-Path $folder '极速互传.exe')
Copy-Item -LiteralPath $Runtime -Destination $folder
Copy-Item -LiteralPath 'target/LICENSES.txt' -Destination $folder
[IO.File]::WriteAllText((Join-Path $folder '使用说明.txt'),[IO.File]::ReadAllText((Join-Path $PSScriptRoot '使用说明.txt')),[Text.UTF8Encoding]::new($true))
$zip=Join-Path $staging 'release.zip'
[IO.Compression.ZipFile]::CreateFromDirectory($folder,$zip,[IO.Compression.CompressionLevel]::Optimal,$true,[Text.Encoding]::UTF8)
$check=Join-Path $staging 'check'
[IO.Compression.ZipFile]::ExtractToDirectory($zip,$check,[Text.Encoding]::UTF8)
foreach($file in (Get-ChildItem $folder -File)){
 $copy=Join-Path (Join-Path $check $name) $file.Name
 if((Get-FileHash $file.FullName).Hash -ne (Get-FileHash $copy).Hash){throw '包内文件校验失败'}
}
[IO.File]::Copy($zip,$destination,$false)
Get-FileHash -LiteralPath $destination |Format-List
Get-ChildItem $folder |Select-Object Name,Length
Get-Item $destination |Select-Object FullName,Length
Write-Output (Join-Path $check $name)
