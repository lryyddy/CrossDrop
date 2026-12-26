param([string]$Runtime = '')
$ErrorActionPreference='Stop'
$root=Join-Path $PSScriptRoot '../target/smoke'
if (!(Test-Path "$root/data/*/settings.bin")) { throw '请先完成 portable_profile 测试。' }
if ([string]::IsNullOrWhiteSpace($Runtime)) {
    $Runtime = Get-ChildItem -Path "${env:ProgramFiles(x86)}\Microsoft Visual Studio" -Filter 'vcruntime140.dll' -Recurse -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match '\\x64\\Microsoft\.VC\d+\.CRT\\vcruntime140\.dll$' } |
        Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if ([string]::IsNullOrWhiteSpace($Runtime) -or !(Test-Path -LiteralPath $Runtime)) {
    throw '未找到 x64 vcruntime140.dll，请通过 -Runtime 参数指定路径。'
}
$exe=Join-Path $root '极速互传.exe'
Copy-Item -LiteralPath (Join-Path $PSScriptRoot '../target/release/crossdrop.exe') -Destination $exe -Force
Copy-Item -LiteralPath $Runtime -Destination $root -Force
$watch=[Diagnostics.Stopwatch]::StartNew()
$child=Start-Process -FilePath $exe -WindowStyle Hidden -WorkingDirectory $root -PassThru
try{
 do {
   Start-Sleep -Milliseconds 150
   $child.Refresh()
   if($child.HasExited){throw "启动失败 $($child.ExitCode)"}
 }while($child.MainWindowHandle -eq 0 -and $watch.Elapsed.TotalSeconds -lt 60)
 if($child.MainWindowHandle -eq 0){throw '找不到应用主窗口'}
 Write-Output "Window $($child.MainWindowTitle), first window in $($watch.ElapsedMilliseconds) ms"
 if($child.MainWindowTitle -ne '极速互传'){throw '窗口标题不符'}
 Start-Sleep -Seconds 2
 $child.Refresh()
 $before=$child.TotalProcessorTime
 Start-Sleep -Seconds 4
 $child.Refresh()
 Write-Output "Working set $([math]::Round($child.WorkingSet64/1MB,1)) MiB, CPU $([math]::Round(($child.TotalProcessorTime-$before).TotalMilliseconds)) ms / 4 s"
 $child.Modules | Where-Object ModuleName -eq 'VCRUNTIME140.dll' | Select-Object FileName
 if(!$child.CloseMainWindow() -or !$child.WaitForExit(8000)){throw '无法正常退出'}
 if($child.ExitCode -ne 0){throw "应用异常退出 $($child.ExitCode)"}
 Write-Output 'Portable release startup and exit PASS'
}finally{
 if(!$child.HasExited){$child.Kill()}
 $child.Dispose()
}
