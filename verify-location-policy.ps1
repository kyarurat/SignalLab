#Requires -Version 7.2
# Compile and run the module's pure permission/AppOps policy. No device is needed.
$ErrorActionPreference='Stop'
$folder=Join-Path $PSScriptRoot '.build\location-policy'
if(Test-Path -LiteralPath $folder){Remove-Item -LiteralPath $folder -Recurse -Force}
[void][IO.Directory]::CreateDirectory($folder)
$source=Join-Path $PSScriptRoot 'module/src/top/kyarurat/signallab/LocationAccess.java'
$test=Join-Path $folder 'LocationAccessCheck.java'
$harness=@'
package top.kyarurat.signallab;
public class LocationAccessCheck {
  static int count;
  static void expect(String name,boolean actual,boolean wanted) {
    count++;
    if(actual!=wanted) throw new AssertionError(name+": expected "+wanted+", got "+actual);
  }
  static boolean allowed(String p,boolean f,boolean c,int fm,int cm,boolean fg,boolean bg,int sdk) {
    return LocationAccess.allowed(p,f,c,fm,cm,fg,bg,sdk);
  }
  public static void main(String[] args) {
    final int OK=LocationAccess.MODE_ALLOWED, NO=LocationAccess.MODE_IGNORED,
      ERROR=LocationAccess.MODE_ERRORED, DEFAULT=LocationAccess.MODE_DEFAULT, FG=LocationAccess.MODE_FOREGROUND;
    expect("gps fine allowed",allowed("gps",true,true,OK,OK,true,false,35),true);
    expect("gps needs fine permission",allowed("gps",false,true,OK,OK,true,false,35),false);
    expect("network coarse allowed",allowed("network",false,true,NO,OK,true,false,35),true);
    expect("fused coarse allowed",allowed("fused",false,true,NO,OK,true,false,35),true);
    expect("foreground mode while foreground",allowed("gps",true,false,FG,NO,true,false,35),true);
    expect("foreground mode while background",allowed("gps",true,false,FG,NO,false,true,35),false);
    expect("background permission required",allowed("network",true,true,OK,OK,false,false,35),false);
    expect("background grant allows allowed mode",allowed("network",true,true,OK,OK,false,true,35),true);
    expect("legacy target background access",allowed("network",true,true,OK,OK,false,false,28),true);
    expect("coarse fallback for network",allowed("network",true,true,NO,OK,true,false,35),true);
    expect("coarse does not rescue gps",allowed("gps",true,true,NO,OK,true,false,35),false);
    expect("both ops ignored",allowed("network",true,true,NO,ERROR,true,false,35),false);
    expect("default mode uses permission",allowed("gps",true,false,DEFAULT,NO,true,false,35),true);
    expect("unsupported provider",allowed("passive",true,true,OK,OK,true,false,35),false);
    expect("background fine foreground-only",allowed("network",true,false,FG,NO,false,true,35),false);
    System.out.println("PASS "+count+" location access decisions including permissions, AppOps, background and legacy targets");
  }
}
'@
Set-Content -LiteralPath $test -Encoding utf8NoBOM -Value $harness
$jdk=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin'} else {Split-Path (Get-Command javac.exe).Source}
& (Join-Path $jdk 'javac.exe') '-J-Duser.language=en' '-encoding' 'UTF-8' '-d' $folder $source $test
if($LASTEXITCODE -ne 0){throw 'LocationAccessCheck compilation failed'}
& (Join-Path $jdk 'java.exe') '-Dfile.encoding=UTF-8' '-cp' $folder 'top.kyarurat.signallab.LocationAccessCheck'
if($LASTEXITCODE -ne 0){throw 'LocationAccessCheck failed'}
