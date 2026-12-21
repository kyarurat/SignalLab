#Requires -Version 7.2
# Compile the production coordinate helper with synthetic projections. No SDK or device needed.
$ErrorActionPreference='Stop'
$work=Join-Path $PSScriptRoot ".build/map-point/$([guid]::NewGuid().ToString('N'))"
[void][IO.Directory]::CreateDirectory($work)
$source=Join-Path $PSScriptRoot 'module/src/top/kyarurat/signallab/MapPoint.java'
$test=Join-Path $PSScriptRoot 'tests/map-point/MapPointCheck.java'
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'}else{Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') '--release' '8' '-encoding' 'UTF-8' '-proc:none' '-d' $work $source $test
if($LASTEXITCODE){throw 'MapPoint test compilation failed'}
& (Join-Path $jdk 'java.exe') '-cp' $work 'top.kyarurat.signallab.MapPointCheck'
if($LASTEXITCODE){throw 'MapPoint checks failed'}
