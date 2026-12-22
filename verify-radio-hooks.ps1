#Requires -Version 7.2
# Run the production post-call handlers with Android/Xposed doubles. No phone needed.
$ErrorActionPreference='Stop'
$work=Join-Path $PSScriptRoot ('.build/radio-hooks/'+[guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($work)
$name='android-json-0.0.20131108.vaadin1.jar'
$jar=Join-Path $PSScriptRoot ".build/$name"
$expected='DFB7BAE2F404CFE0B72B4D23944698CB716B7665171812A0A4D0F5926C0FAC79'
if(!(Test-Path -LiteralPath $jar -PathType Leaf)){
    $temp=Join-Path $work $name
    & curl.exe --fail --silent --show-error --retry 2 --output $temp "https://repo.maven.apache.org/maven2/com/vaadin/external/google/android-json/0.0.20131108.vaadin1/$name"
    if($LASTEXITCODE -or (Get-FileHash -LiteralPath $temp).Hash -ne $expected){throw "Invalid $name"}
    [IO.File]::Copy($temp,$jar)
}
if((Get-FileHash -LiteralPath $jar).Hash -ne $expected){throw "Invalid $name"}
# Keep all production code. Only imports supplied by the on-device runtime are replaced.
$sources=foreach($file in 'RadioHooks.java','RadioReadings.java'){
    $dest=Join-Path $work $file
    $source=Join-Path $PSScriptRoot "module/src/top/kyarurat/signallab/$file"
    Get-Content -LiteralPath $source -Encoding utf8 |
        Where-Object {$_ -notmatch '^import (android\.|de\.robv\.android\.xposed\.)'} |
        Set-Content -LiteralPath $dest -Encoding utf8NoBOM
    $dest
}
$fixtures=Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'tests/radio-hooks') -Filter '*.java' -File |
    Select-Object -ExpandProperty FullName
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'}else{Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') --release 8 -encoding UTF-8 -proc:none -classpath $jar -d $work $sources $fixtures
if($LASTEXITCODE){throw 'Radio hook test compilation failed'}
& (Join-Path $jdk 'java.exe') -cp "$work;$jar" top.kyarurat.signallab.RadioHookCheck
if($LASTEXITCODE){throw 'Radio hook regression'}
