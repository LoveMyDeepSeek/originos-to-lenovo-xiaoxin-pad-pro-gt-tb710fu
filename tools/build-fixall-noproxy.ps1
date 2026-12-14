# Merge build: one LSPosed module (com.tb710.fixall) from our 5 fix modules' sources.
#   sources: launcheranim/probe + vivo-islandfix + cpuinfo(3 entries) + tb710.softcipher + fixall's own MultiFreeformFix
#   entries: see app\assets\xposed_init (LSPosed instantiates every line)

[CmdletBinding()]
param(
  [string]$Root     = '<path>',
  [string]$OutName  = 'tb710-fixall.apk',
  [string]$Jdk      = '<path>',
  [string]$Sdk      = '<path>',
  [string]$Keystore = '<path>',
  [string]$KsAlias  = 'release_key',
  [string]$KsPassFile = '<path>'
)

$ErrorActionPreference = 'Stop'
$bt = "$Sdk\build-tools\34.0.0"
$aj = "$Sdk\platforms\android-34\android.jar"
$env:JAVA_HOME = $Jdk
$env:ANDROID_HOME = $Sdk
$env:ANDROID_SDK_ROOT = $Sdk

$srcRoots = @(
  (Join-Path $Root 'app\src'),
  '<path>',
  '<path>',
  '<path>',
  '<path>'
)
$stubRoot = '<path>'

$build  = Join-Path $Root 'build'
$clsDir = Join-Path $build 'classes'
$stubD  = Join-Path $build 'stub-classes'
$dexDir = Join-Path $build 'dex'
$outDir = Join-Path $Root 'out'

function Step($m) { Write-Host "== $m" -ForegroundColor Cyan }
function Run([string]$Exe, [string[]]$ArgList, [string]$Label) {
  $o = Join-Path $build "$Label.out.txt"; $e = Join-Path $build "$Label.err.txt"
  $eap = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  & $Exe @ArgList 1> $o 2> $e
  $rc = $LASTEXITCODE
  $ErrorActionPreference = $eap
  $t = ''
  foreach ($f in @($o,$e)) { if (Test-Path $f) { $x = Get-Content $f -Raw -ErrorAction SilentlyContinue; if ($x) { $t += $x } } }
  return @{ rc = $rc; text = $t }
}
function Die($m) { Write-Host "ERROR: $m" -ForegroundColor Red; exit 1 }

Step "clean"
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
foreach ($d in @($clsDir,$stubD,$dexDir,$outDir)) { New-Item -ItemType Directory -Force $d | Out-Null }

Step "verify toolchain"
foreach ($f in @("$Jdk\bin\javac.exe","$bt\aapt2.exe","$bt\d8.bat","$bt\zipalign.exe","$bt\apksigner.bat","$bt\dexdump.exe",$aj)) {
  if (-not (Test-Path $f)) { Die "missing: $f" }
}
Write-Host "   toolchain OK"

Step "javac (xposed api stub)"
[string[]]$stubSrc = @(Get-ChildItem $stubRoot -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$r = Run "$Jdk\bin\javac.exe" (@('-nowarn','-encoding','UTF-8','-source','8','-target','8','-Xlint:-options','-parameters','-bootclasspath',$aj,'-d',$stubD) + $stubSrc) 'javac-stub'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'javac (stub) failed' }
Write-Host "   $((Get-ChildItem $stubD -Recurse -Filter *.class).Count) stub class(es)"

Step "aapt2 link (no res; label is a literal)"
$baseApk = Join-Path $build 'base.apk'
$linkArgs = @('link','-o',$baseApk,'-I',$aj,
              '--manifest',(Join-Path $Root 'app\AndroidManifest.xml'),
              '-A',(Join-Path $Root 'app\assets'),
              '--min-sdk-version','26','--target-sdk-version','34',
              '--version-code','1','--version-name','1.0-merged')
$r = Run "$bt\aapt2.exe" $linkArgs 'aapt2link'
if ($r.rc -ne 0 -or -not (Test-Path $baseApk)) { Write-Host $r.text; Die 'aapt2 link failed' }
Write-Host ("   base.apk = {0:N0} bytes" -f (Get-Item $baseApk).Length)

Step "javac (merged module)"
[string[]]$srcs = @()
foreach ($sr in $srcRoots) {
  if (-not (Test-Path $sr)) { Die "missing source root: $sr" }
  $srcs += @(Get-ChildItem $sr -Recurse -Filter *.java | ForEach-Object { $_.FullName })
}
Write-Host "   source files: $($srcs.Count)"
$javacArgs = @('-nowarn','-encoding','UTF-8','-source','8','-target','8','-Xlint:-options','-parameters',
               '-bootclasspath',$aj,'-classpath',$stubD,'-d',$clsDir) + $srcs
$r = Run "$Jdk\bin\javac.exe" $javacArgs 'javac'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'javac (merged) failed' }
Write-Host "   $((Get-ChildItem $clsDir -Recurse -Filter *.class).Count) class(es)"

# every entry named in xposed_init must be a compiled class
Step "d8"
$classJar = Join-Path $build 'classes.jar'
$r = Run "$Jdk\bin\jar.exe" @('cf',$classJar,'-C',$clsDir,'.') 'jar'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'jar failed' }
$r = Run "$bt\d8.bat" @('--min-api','26','--output',$dexDir,$classJar) 'd8'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'd8 failed' }
if (-not (Test-Path "$dexDir\classes.dex")) { Die 'd8 produced no classes.dex' }
Write-Host ("   classes.dex = {0:N0} bytes" -f (Get-Item "$dexDir\classes.dex").Length)

Step "check xposed_init entries"
$entries = @(Get-Content (Join-Path $Root 'app\assets\xposed_init') | Where-Object { $_.Trim() -ne '' })
foreach ($e in $entries) {
  $cls = Join-Path $clsDir (($e.Trim() -replace '\.','\') + '.class')
  if (-not (Test-Path $cls)) { Die "xposed_init entry not compiled: $e" }
  Write-Host "   ok: $e"
}
Step "package unsigned"
$unsigned = Join-Path $build 'unsigned.apk'
Copy-Item $baseApk $unsigned -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unsigned,'Update')
try {
  $entry = $zip.CreateEntry('classes.dex',[System.IO.Compression.CompressionLevel]::Optimal)
  $es = $entry.Open(); $fs = [IO.File]::OpenRead("$dexDir\classes.dex")
  $fs.CopyTo($es); $fs.Close(); $es.Close()
} finally { $zip.Dispose() }
Step "zipalign"
$aligned = Join-Path $build 'aligned.apk'
$r = Run "$bt\zipalign.exe" @('-f','-p','4',$unsigned,$aligned) 'zipalign'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'zipalign failed' }

Step "apksigner sign"
if (-not (Test-Path $Keystore)) { Die "keystore not found: $Keystore" }
$final = Join-Path $outDir $OutName
$r = Run "$bt\apksigner.bat" @('sign','--ks',$Keystore,'--ks-key-alias',$KsAlias,
        '--ks-pass',"file:$KsPassFile",
        '--v1-signing-enabled','true','--v2-signing-enabled','true','--v3-signing-enabled','true',
        '--out',$final,$aligned) 'apksigner'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'apksigner failed' }

Step "verify"
$r = Run "$bt\apksigner.bat" @('verify','--print-certs',$final) 'verify'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'apksigner verify failed' }
Write-Host ((($r.text -split [char]10) | Select-Object -First 2) -join [char]10)

Step "dex entries (dexdump)"
& "$bt\dexdump.exe" -f "$dexDir\classes.dex" 2>&1 | Out-Null
$dump = & "$bt\dexdump.exe" -d "$dexDir\classes.dex" 2>&1
foreach ($e in $entries) {
  $desc = 'L' + ($e.Trim() -replace '\.','/') + ';'
  $found = @($dump | Where-Object { $_ -match [regex]::Escape($desc) }).Count -gt 0
  Write-Host ("   {0} {1}" -f ($(if ($found) {'OK  '} else {'MISS'})), $desc)
  if (-not $found) { Die "entry missing in dex: $e" }
}
$finalSize = (Get-Item $final).Length
Write-Host ''
Write-Host ('DONE: ' + $final + '  (' + $finalSize + ' bytes)') -ForegroundColor Green
Write-Host ('md5 : ' + (Get-FileHash $final -Algorithm MD5).Hash)
