#Requires -Version 7.2
# Run production methods against small JVM doubles, without a phone or network.
$ErrorActionPreference='Stop'
$model=Join-Path $PSScriptRoot 'module/src/top/kyarurat/signallab'
$work=Join-Path $PSScriptRoot ('.build/activity/'+[guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($work)
$fixture=Get-Content -LiteralPath (Join-Path $PSScriptRoot 'tests/activity/ActivityCheck.java') -Raw -Encoding utf8
foreach($activity in 'PanelActivity','CaptureActivity'){
    $source=Get-Content -LiteralPath (Join-Path $model "$activity.java") -Raw -Encoding utf8
    $methods=if($activity -eq 'PanelActivity'){'handleBack','cancelBack','releasePanel'}else{'readTicket','collectNetwork'}
    foreach($name in $methods){
        $match=[regex]::Match($source,"(?ms)^    private (?:static )?\w+ $name\([^\n]*\) \{.*?^    \}")
        if(!$match.Success){throw "Missing $activity.$name. Update the activity fixture."}
        $fixture=$fixture.Replace("// METHOD $name",$match.Value)
    }
}
$test=Join-Path $work 'ActivityCheck.java'
Set-Content -LiteralPath $test -Value $fixture -Encoding utf8NoBOM
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'}else{Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') --release 8 -encoding UTF-8 -proc:none -d $work $test
if($LASTEXITCODE){throw 'Activity fixture compilation failed'}
& (Join-Path $jdk 'java.exe') -ea -cp $work ActivityCheck
if($LASTEXITCODE){throw 'Activity lifecycle regression'}
