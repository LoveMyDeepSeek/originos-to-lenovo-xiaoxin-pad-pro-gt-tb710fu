# Merge build: one LSPosed module (com.tb710.fixall) from our 5 fix modules' sources
#   + a face-bridge module merged in as a single LSP module APK.
#   sources: launcheranim/probe + vivo-islandfix + cpuinfo(3 entries) + tb710.softcipher + fixall's own classes
#   face   : the face classes are not recompiled here;
#            tools\MergeFaceDex.java renames them in-place in the dex library to merge into one classes.dex

#   entries: see app\assets\xposed_init (framework instantiates every line)

[CmdletBinding()]
param(
  [string]$Root     = '<path>',
  [string]$OutName  = 'tb710-fixall.apk',
  [string]$Jdk      = '<path>',
  [string]$Sdk      = '<path>',
  [string]$Keystore = '<path>',
  [string]$KsAlias  = 'release_key',
  [string]$KsPassFile = '<path>',
  [string]$FaceDex     = '',
  [string]$FaceMergeSrc = '',
  [string]$DexlibCp    = ''
)
if (-not $FaceDex)      { $FaceDex = Join-Path $Root 'face\classes.author.dex' }
if (-not $FaceMergeSrc) { $FaceMergeSrc = Join-Path $Root 'tools\MergeFaceDex.java' }
$FaceDexMd5 = '4AEF32CAABC1420485AA29287B253731'   # face dex to merge (provide your own compatible build)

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
  # NOTE: Start-Process 在 PS5.1 下会因 NO_PROXY/no_proxy 重复而抛 "Item has already been added"
  $prev = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  $out = (& $Exe @ArgList 2>&1 | Out-String)
  $rc = $LASTEXITCODE
  $ErrorActionPreference = $prev
  return @{ rc = $rc; text = $out }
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

Step "d8"
$classJar = Join-Path $build 'classes.jar'
$r = Run "$Jdk\bin\jar.exe" @('cf',$classJar,'-C',$clsDir,'.') 'jar'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'jar failed' }
$r = Run "$bt\d8.bat" @('--min-api','26','--output',$dexDir,$classJar) 'd8'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'd8 failed' }
if (-not (Test-Path "$dexDir\classes.dex")) { Die 'd8 produced no classes.dex' }
Write-Host ("   classes.dex = {0:N0} bytes" -f (Get-Item "$dexDir\classes.dex").Length)

Step "merge face dex (com.tb710.face -> com.tb710.fixall)"
if (-not (Test-Path $FaceDex)) { Die "missing face dex: $FaceDex" }
if (-not (Test-Path $FaceMergeSrc)) { Die "missing merge tool source: $FaceMergeSrc" }
$faceMd5 = (Get-FileHash $FaceDex -Algorithm MD5).Hash
if ($faceMd5 -ne $FaceDexMd5) { Die "face dex is not the author original: $faceMd5 != $FaceDexMd5" }
if (-not $DexlibCp) {
  $sm = "$Sdk\cmdline-tools\latest\lib\external"
  $DexlibCp = (@(
    "$sm\com\android\tools\smali\smali-dexlib2\3.0.3\smali-dexlib2-3.0.3.jar",
    "$sm\com\android\tools\smali\smali-util\3.0.3\smali-util-3.0.3.jar",
    "$sm\com\google\guava\guava\32.0.1-jre\guava-32.0.1-jre.jar",
    "$sm\com\google\guava\failureaccess\1.0.1\failureaccess-1.0.1.jar",
    "$sm\org\checkerframework\checker-qual\3.33.0\checker-qual-3.33.0.jar",
    "$sm\com\google\errorprone\error_prone_annotations\2.28.0\error_prone_annotations-2.28.0.jar",
    "$sm\com\google\j2objc\j2objc-annotations\2.8\j2objc-annotations-2.8.jar",
    "$sm\com\google\code\findbugs\jsr305\3.0.2\jsr305-3.0.2.jar"
  ) | ForEach-Object { if (-not (Test-Path $_)) { Die "missing dexlib2 jar: $_" }; $_ }) -join ';'
}
$mergeToolD = Join-Path $build 'mergetool-classes'
New-Item -ItemType Directory -Force $mergeToolD | Out-Null
$r = Run "$Jdk\bin\javac.exe" @('-nowarn','-encoding','UTF-8','-classpath',$DexlibCp,'-d',$mergeToolD,$FaceMergeSrc) 'javac-mergeface'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'javac (MergeFaceDex) failed' }
$mergedDex = Join-Path $build 'classes-merged.dex'
$r = Run "$Jdk\bin\java.exe" @('-cp',("$mergeToolD;" + $DexlibCp),'MergeFaceDex',$FaceDex,"$dexDir\classes.dex",$mergedDex) 'mergeface'
if ($r.rc -ne 0) { Write-Host $r.text; Die 'MergeFaceDex failed' }
Write-Host (($r.text -split [char]10) | Where-Object { $_ } | ForEach-Object { "   $_" } | Out-String)
$packDex = $mergedDex

Step "check xposed_init entries (javac 编的 + face dex 带过来的)"
$entries = @(Get-Content (Join-Path $Root 'app\assets\xposed_init') | Where-Object { $_.Trim() -ne '' })
Write-Host "   entries: $($entries.Count)"
$mdump = & "$bt\dexdump.exe" -f $packDex 2>&1
foreach ($e in $entries) {
  $desc = 'L' + ($e.Trim() -replace '\.','/') + ';'
  $found = @($mdump | Where-Object { $_ -match [regex]::Escape($desc) }).Count -gt 0
  if (-not $found) { Die "xposed_init entry missing in merged dex: $e" }
}
Write-Host "   all entries present in merged dex"
# 老包名不能残留：合并后 dex 里只允许 com/tb710/fixall
$dexText = [Text.Encoding]::GetEncoding(28591).GetString([IO.File]::ReadAllBytes($packDex))
if ($dexText.Contains('com/tb710/aiofix') -or $dexText.Contains('com.tb710.aiofix')) { Die 'old aiofix package still in merged dex' }
Write-Host "   no com.tb710.aiofix left in merged dex"

Step "package unsigned"
$unsigned = Join-Path $build 'unsigned.apk'
Copy-Item $baseApk $unsigned -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unsigned,'Update')
try {
  $entry = $zip.CreateEntry('classes.dex',[System.IO.Compression.CompressionLevel]::Optimal)
  $es = $entry.Open(); $fs = [IO.File]::OpenRead($packDex)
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
& "$bt\dexdump.exe" -f $packDex 2>&1 | Out-Null
$dump = & "$bt\dexdump.exe" -d $packDex 2>&1
if (@($dump | Select-String -Pattern 'Failure to verify').Count -ne 0) { $dump | Select-String 'Failure'; Die 'merged dex fails ART verifier' }
foreach ($e in $entries) {
  $desc = 'L' + ($e.Trim() -replace '\.','/') + ';'
  $found = @($dump | Where-Object { $_ -match [regex]::Escape($desc) }).Count -gt 0
  Write-Host ("   {0} {1}" -f ($(if ($found) {'OK  '} else {'MISS'})), $desc)
  if (-not $found) { Die "entry missing in dex: $e" }
}

Step "face bridge self-check"
foreach ($t in @('Lcom/tb710/fixall/FaceEngineService;','Lcom/tb710/fixall/FaceHalBridge;',
                 'Lcom/tb710/fixall/FaceProtocol;','Lcom/tb710/fixall/FaceUnlockHook;',
                 'Lcom/tb710/fixall/Hook;','Lcom/tb710/fixall/EnumRetryHook;')) {
  if (-not (@($dump | Where-Object { $_ -match [regex]::Escape($t) }).Count -gt 0)) { Die "merged dex missing $t" }
}
$mf = & "$bt\aapt2.exe" dump xmltree --file AndroidManifest.xml $final 2>&1
if (-not (@($mf | Where-Object { $_ -match 'com\.tb710\.fixall\.FaceEngineService' }).Count -ge 1)) { Die 'manifest lost FaceEngineService' }
if (-not (@($mf | Where-Object { $_ -match ':face' }).Count -ge 1)) { Die 'manifest lost :face process' }
if (-not (@($mf | Where-Object { $_ -match 'com\.tbsmart\.levision' }).Count -ge 1)) { Die 'manifest lost <queries> com.tbsmart.levision' }
Write-Host "   face bridge classes + manifest OK"

$finalSize = (Get-Item $final).Length
Write-Host ''
Write-Host ('DONE: ' + $final + '  (' + $finalSize + ' bytes)') -ForegroundColor Green
Write-Host ('md5 : ' + (Get-FileHash $final -Algorithm MD5).Hash)
