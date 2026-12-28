#Requires -Version 7.2
# Host-side test of the production snapshot model with Android's JSON API and in-memory storage.
$ErrorActionPreference='Stop'
$work=Join-Path $PSScriptRoot ('.build/snapshot-replay/'+[guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($work)
$name='android-json-0.0.20131108.vaadin1.jar'
$jar=Join-Path $PSScriptRoot ".build/$name"
$expected='DFB7BAE2F404CFE0B72B4D23944698CB716B7665171812A0A4D0F5926C0FAC79'
if(!(Test-Path -LiteralPath $jar -PathType Leaf)){
    $url="https://repo.maven.apache.org/maven2/com/vaadin/external/google/android-json/0.0.20131108.vaadin1/$name"
    $temp=Join-Path $work $name
    & curl.exe --fail --silent --show-error --retry 2 --output $temp $url
    if($LASTEXITCODE -or (Get-FileHash -LiteralPath $temp).Hash -ne $expected){throw "Invalid $name"}
    [IO.File]::Copy($temp,$jar)
}
if((Get-FileHash -LiteralPath $jar).Hash -ne $expected){throw "Invalid $name"}
$model=Join-Path $PSScriptRoot 'module/src/top/kyarurat/signallab'
$src=Join-Path $model 'Environments.java'
$profiles=Join-Path $model 'AppProfiles.java'
$motion=Join-Path $model 'MotionModel.java'
$scope=Join-Path $model 'ScopeSessions.java'
$startup=Join-Path $model 'StartupConfig.java'
$saved=Join-Path $model 'SavedConfig.java'
$requests=Join-Path $model 'PanelRequest.java'
$copy=Join-Path $work 'Environments.java'
# Only the Android clock and preference imports are replaced by package-local doubles.
Get-Content -LiteralPath $src -Encoding utf8 | Where-Object {$_ -notmatch '^import android\.'} | Set-Content -LiteralPath $copy -Encoding utf8NoBOM
$test=Join-Path $PSScriptRoot 'tests/snapshot-replay/SnapshotCheck.java'
$motionTest=Join-Path $PSScriptRoot 'tests/snapshot-replay/MotionCheck.java'
$startupTest=Join-Path $PSScriptRoot 'tests/snapshot-replay/StartupCheck.java'
$recoveryTest=Join-Path $PSScriptRoot 'tests/snapshot-replay/RecoveryCheck.java'
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'}else{Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') --release 8 -encoding UTF-8 -proc:none -classpath $jar -d $work $copy $profiles $motion $scope $startup $saved $requests $test $motionTest $startupTest $recoveryTest
if($LASTEXITCODE){throw 'Snapshot test compilation failed'}
& (Join-Path $jdk 'java.exe') -cp "$work;$jar" top.kyarurat.signallab.SnapshotCheck
if($LASTEXITCODE){throw 'Snapshot model regression'}
& (Join-Path $jdk 'java.exe') -cp "$work;$jar" top.kyarurat.signallab.MotionCheck
if($LASTEXITCODE){throw 'Motion model regression'}
& (Join-Path $jdk 'java.exe') -cp "$work;$jar" top.kyarurat.signallab.StartupCheck
if($LASTEXITCODE){throw 'Startup configuration regression'}
& (Join-Path $jdk 'java.exe') -cp "$work;$jar" top.kyarurat.signallab.RecoveryCheck
if($LASTEXITCODE){throw 'Configuration recovery regression'}
