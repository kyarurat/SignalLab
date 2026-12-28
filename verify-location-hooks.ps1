#Requires -Version 7.2
# Run after build.ps1. Only uses the local APK and a JDK 17 test fixture.
param([string]$Apk = (Join-Path $PSScriptRoot 'out/module.apk'))
$ErrorActionPreference='Stop'
$source=Get-Content -Raw -Encoding utf8 (Join-Path $PSScriptRoot 'module/src/top/kyarurat/signallab/LocationFallback.java')
$start=$source.IndexOf('private static void installSingleRequest()')
$stop=$source.IndexOf('private static XC_MethodHook.Unhook hookCurrentLocation()')
if($start -lt 0 -or $stop -le $start){throw 'LocationFallback changed; check the hook fixture.'}
$fixture=@'
import java.nio.*;
import java.util.zip.*;
class HookCheck {
    // Exercise the real registration sequence with two injectable failures.
    static String events;
    static int failure;
    static class CancellationSignal {}
    static void cancelFor(CancellationSignal caller) {}
    static class XposedBridge { static void log(String message) {} }
    static class XC_MethodHook {
        static class MethodHookParam { Object thisObject; }
        protected void afterHookedMethod(MethodHookParam p) {}
        static class Unhook { void unhook(){events+=" undo";} }
    }
    static class XposedHelpers {
        static XC_MethodHook.Unhook findAndHookMethod(Class<?> type,String name,XC_MethodHook hook){
            events+=" "+name;
            if(failure==1)throw new NoSuchMethodError(name);
            return failure==2?null:new XC_MethodHook.Unhook();
        }
    }
    static XC_MethodHook.Unhook hookCurrentLocation(){
        events+=" request";
        if(failure==3)throw new NoSuchMethodError();
        return failure==4?null:new XC_MethodHook.Unhook();
    }
    // INSTALL_METHOD
    static void expect(int mode,String expected){
        events=""; failure=mode; installSingleRequest();
        if(!events.equals(expected))throw new AssertionError("case "+mode+": "+events);
    }
    static String string(ByteBuffer b,int id){
        int offset=b.getInt(b.getInt(60)+id*4);
        while(b.get(offset++)<0){} // skip the ULEB128 string length
        int end=offset;
        while(b.get(end)!=0)end++;
        return new String(b.array(),offset,end-offset,java.nio.charset.StandardCharsets.UTF_8);
    }
    static boolean inspect(byte[] dex){
        // DEX method_ids contain the declaring type and name. ArrayDeque has
        // long supported both operations, so matching names alone is incorrect.
        ByteBuffer b=ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN);
        boolean current=false;
        for(int i=0,off=b.getInt(92);i<b.getInt(88);i++,off+=8){
            String method=string(b,b.getInt(off+4));
            int type=Short.toUnsignedInt(b.getShort(off));
            String owner=string(b,b.getInt(b.getInt(68)+type*4));
            if(owner.equals("Ltop/kyarurat/signallab/LocationFallback;") && method.equals("installSingleRequest"))current=true;
            if((method.equals("addLast") || method.equals("removeFirst")) &&
                (owner.equals("Ljava/util/List;") || owner.equals("Ljava/util/ArrayList;") ||
                 owner.equals("Ljava/util/SequencedCollection;")))throw new AssertionError(owner+"->"+method);
        }
        return current;
    }
    public static void main(String[] args)throws Exception{
        expect(0," cancel request");
        expect(1," cancel"); expect(2," cancel");
        expect(3," cancel request undo"); expect(4," cancel request undo");
        System.out.println("PASS 5 hook registration and rollback cases");
        boolean current=false;
        try(ZipFile zip=new ZipFile(args[0])){
            for(ZipEntry e:zip.stream().filter(x->x.getName().matches("classes[0-9]*\\.dex")).toList()){
                try(var in=zip.getInputStream(e)){current|=inspect(in.readAllBytes());}
            }
        }
        if(!current)throw new AssertionError("Build a fresh SignalLab APK first");
        System.out.println("PASS no API 35 List.addLast/removeFirst references in APK");
    }
}
'@
$folder=Join-Path $PSScriptRoot '.build/location-hooks'
[void][IO.Directory]::CreateDirectory($folder)
$test=Join-Path $folder 'HookCheck.java'
Set-Content -LiteralPath $test -Encoding utf8NoBOM -Value $fixture.Replace('// INSTALL_METHOD',$source.Substring($start,$stop-$start))
$java=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin/java.exe'} else {'java'}
& $java '-Dfile.encoding=UTF-8' $test (Resolve-Path -LiteralPath $Apk).Path
if($LASTEXITCODE -ne 0){throw 'Location hook checks failed'}

# Exercise the actual stream logic and registration hooks with a controllable clock.
$begin=$source.IndexOf('static void tick(){')
$end=$source.IndexOf('private static final class OneFix')
$install=$source.IndexOf('static void install(){')
$cut=$source.IndexOf('XposedHelpers.findAndHookMethod(LocationManager.class,"getLastKnownLocation"')
if ($begin -lt 0 -or $end -le $begin -or $install -le $end -or $cut -le $install) {throw 'LocationFallback changed; check listener fixture.'}
$methods=$source.Substring($begin,$end-$begin)+$source.Substring($install,$cut-$install)+'}'
$fixture=Get-Content -Raw -Encoding utf8 (Join-Path $PSScriptRoot 'tests/location-hooks/ListenerCheck.java')
$test=Join-Path $folder 'ListenerCheck.java'
Set-Content -LiteralPath $test -Encoding utf8NoBOM -Value $fixture.Replace('// PRODUCTION_METHODS',$methods)
& $java '-Dfile.encoding=UTF-8' $test
if($LASTEXITCODE -ne 0){throw 'Location listener checks failed'}
