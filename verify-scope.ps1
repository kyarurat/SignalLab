#Requires -Version 7.2
# Compile the production session tracker directly. No Android SDK or phone is used.
$ErrorActionPreference='Stop'
$work=Join-Path $PSScriptRoot ('.build/scope/'+[guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($work)
$source=Join-Path $PSScriptRoot 'module/src/top/kyarurat/signallab/ScopeSessions.java'
$test=Join-Path $PSScriptRoot 'tests/scope/ScopeSessionsCheck.java'
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'}else{Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') --release 8 -encoding UTF-8 -proc:none -d $work $source $test
if($LASTEXITCODE){throw 'Scope session test compilation failed'}
& (Join-Path $jdk 'java.exe') -cp $work top.kyarurat.signallab.ScopeSessionsCheck
if($LASTEXITCODE){throw 'Scope session regression'}
