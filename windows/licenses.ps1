$ErrorActionPreference='Stop'
$registry=(Get-ChildItem "$HOME/.cargo/registry/src" -Directory|Select-Object -First 1).FullName
$lines=cargo tree --locked --offline --target x86_64-pc-windows-msvc --edges normal --prefix none --format '{p}|{l}'
if ($LASTEXITCODE) { throw 'cargo tree failed' }
$dest=Join-Path $PSScriptRoot 'target/LICENSES.txt'
$writer=[IO.StreamWriter]::new($dest,$false,[Text.UTF8Encoding]::new($true))
$seen=@{}
try{
 $writer.WriteLine("极速互传 Windows 1.0.2 · Third-party components and license texts")
 $writer.WriteLine("Slint is used under the Slint Royalty-free Desktop, Mobile, and Web Applications License 2.0.")
 foreach($line in ($lines | Sort-Object -Unique)) {
  if($line -notmatch '^(\S+) v([^ |]+)\|([^(]*)'){continue}
  $key=$Matches[1]+'-'+$Matches[2]
  if ($seen[$key]) {continue}
  $seen[$key]=$true
  $path=Join-Path $registry $key
  if(!(Test-Path $path)){throw "Cannot locate registry dependency $key"}
  $writer.WriteLine()
  $writer.WriteLine("------------ $key   $($Matches[3]) ------------")
  $files=Get-ChildItem -LiteralPath $path -File | Where-Object Name -Match '^(LICENSE|COPYING|NOTICE|UNLICENSE|COPYRIGHT|LICENCE)(\.|-|_|$)'
  if($key -match '^(slint|i-slint-)'){$files=Get-ChildItem "$registry/slint-1.19.1/LICENSES/*Royalty*"}
  if(!$files){$files=Get-ChildItem $path -Recurse -File | Where-Object Name -Match '^(LICENSE|COPYING|NOTICE|LICENCE)(\.|-|_|$)'}
  if(!$files){Write-Output "No separate license $key"}
  foreach($file in $files){
   $digest=(Get-FileHash -LiteralPath $file.FullName).Hash
   if($seen[$digest]){$writer.WriteLine("See $($seen[$digest]) above for identical license text.");continue}
   $seen[$digest]=$key+' '+$file.Name
   $writer.WriteLine($file.Name);$writer.WriteLine([IO.File]::ReadAllText($file.FullName))
  }
 }
}finally{$writer.Close()}
Get-Item $dest | Select-Object Name, Length
