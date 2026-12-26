$libs=@('junit\junit\4.13.2','org.hamcrest\hamcrest-core\1.3','org.bouncycastle\*\1.79','org.jetbrains.kotlin\kotlin-stdlib\2.3.10','org.jetbrains.kotlinx\kotlinx-coroutines-core-jvm\1.10.2','org.jetbrains.kotlinx\kotlinx-serialization-json-jvm\1.8.1','org.jetbrains.kotlinx\kotlinx-serialization-core-jvm\1.8.1') | ForEach-Object { Get-ChildItem "$HOME\.gradle\caches\modules-2\files-2.1\$_\*\*.jar" | Select-Object -ExpandProperty FullName }
$cp = $libs -join ';'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }
& $java '-Dstdout.encoding=UTF-8' '-Dfile.encoding=UTF-8' -cp $cp (Join-Path $PSScriptRoot 'Android125.java') $args[0] $args[1]
exit $LASTEXITCODE
