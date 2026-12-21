#Requires -Version 7.2
# Offline JDK 17 check. No device, SDK, network or user-supplied Key.
$ErrorActionPreference='Stop'
$work=Join-Path $PSScriptRoot ".build/amap-settings/$([guid]::NewGuid().ToString('N'))"
[void][IO.Directory]::CreateDirectory($work)
$tests=Join-Path $PSScriptRoot 'tests/amap-settings'
$source=Get-Content -LiteralPath (Join-Path $PSScriptRoot 'module/src/top/kyarurat/signallab/AmapSettings.java') -Raw -Encoding utf8
# Resolve only platform services to package-local doubles. All production method
# bodies, including AES/GCM encryption and decryption, run unchanged.
$copy=Join-Path $work 'AmapSettings.java'
$source=$source -replace '(?m)^import (?:android\.[\w.]+|java\.security\.KeyStore|javax\.crypto\.KeyGenerator);',''
Set-Content -LiteralPath $copy -Encoding utf8NoBOM -Value $source
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'}else{Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') '-encoding' 'UTF-8' '-proc:none' '-d' $work $copy `
    (Join-Path $tests 'AndroidDoubles.java') (Join-Path $tests 'AmapSettingsCheck.java')
if($LASTEXITCODE){throw 'AmapSettings test compilation failed'}
& (Join-Path $jdk 'java.exe') '-cp' $work 'top.kyarurat.signallab.AmapSettingsCheck'
if($LASTEXITCODE){throw 'AmapSettings checks failed'}
