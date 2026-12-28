#Requires -Version 7.2
# Run after build.ps1 -PrepareOnly with the same ToolsDir. No APK or phone required.
param([string]$ToolsDir=(Join-Path $PSScriptRoot '.tools'))
$ErrorActionPreference='Stop'
$api=Join-Path $ToolsDir 'libxposed/102.0.0/api/classes.jar'
$android=Join-Path $ToolsDir 'android-37.0/android.jar'
foreach($jar in $api,$android){
    if(!(Test-Path -LiteralPath $jar -PathType Leaf)){throw "Missing $jar. Run build.ps1 -PrepareOnly first."}
}
$work=Join-Path $PSScriptRoot ('.build/modern-bridge/'+[guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($work)
$entry=Join-Path $PSScriptRoot 'module/modern/top/kyarurat/signallab/ModernEntry.java'
$test=Join-Path $PSScriptRoot 'tests/modern/ModernBridgeCheck.java'
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'}else{Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') --release 17 -encoding UTF-8 -proc:none -cp "$api;$android" -d $work $entry $test
if($LASTEXITCODE){throw 'Modern bridge test compilation failed'}
& (Join-Path $jdk 'java.exe') -cp "$work;$api;$android" top.kyarurat.signallab.ModernBridgeCheck
if($LASTEXITCODE){throw 'Modern bridge regression'}
